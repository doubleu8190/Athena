#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(git rev-parse --show-toplevel)"
cd "$REPO_ROOT"

HIGH_RISK_LINE_THRESHOLD=300
HIGH_RISK_PACKAGE_THRESHOLD=3

usage() {
  cat <<'EOF'
用法:
  scripts/review/gate.sh --fast
  scripts/review/gate.sh --affected-tests [--mode working|staged|branch] [--base <ref>]
  scripts/review/gate.sh --diff-meta [--mode working|staged|branch] [--base <ref>]
  scripts/review/gate.sh --install-hooks
  scripts/review/gate.sh --help

说明:
  --fast            执行无外部容器依赖的后端快速静态门禁（Checkstyle + ArchUnit）。
  --affected-tests  按变更文件推断顶层包并运行对应后端集成测试（需依赖服务就绪）。
  --diff-meta       输出变更规模、触及包、高风险原因与推荐 AI 审核路由（KEY=VALUE）。
  --install-hooks   配置 core.hooksPath 为 .githooks 并确保 Hook 可执行。
EOF
}

resolve_java_home() {
  local current_major=""
  if command -v java >/dev/null 2>&1; then
    current_major="$(java -version 2>&1 | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -n 1 || true)"
  fi

  if [ "$current_major" = "25" ]; then
    return 0
  fi

  local candidate
  for candidate in /opt/homebrew/opt/openjdk@25 /usr/local/opt/openjdk@25; do
    if [ -x "$candidate/bin/java" ]; then
      export JAVA_HOME="$candidate"
      export PATH="$JAVA_HOME/bin:$PATH"
      return 0
    fi
  done

  echo "错误: 未检测到 JDK 25，且 /opt/homebrew/opt/openjdk@25 与 /usr/local/opt/openjdk@25 均不可用。" >&2
  return 1
}

detect_base_ref() {
  local requested="${1:-}"
  if [ -n "$requested" ]; then
    echo "$requested"
    return 0
  fi

  local ref
  for ref in origin/main main origin/athena_java athena_java; do
    if git rev-parse --verify --quiet "$ref" >/dev/null; then
      echo "$ref"
      return 0
    fi
  done

  echo "HEAD"
}

list_changed_files() {
  local mode="$1"
  local base_ref="$2"

  case "$mode" in
    working)
      {
        git diff --name-only HEAD
        git ls-files --others --exclude-standard
      } | sort -u
      ;;
    staged)
      git diff --cached --name-only | sort -u
      ;;
    branch)
      git diff --name-only "${base_ref}...HEAD" | sort -u
      ;;
    *)
      echo "错误: 不支持的 --mode 值: $mode（可选 working | staged | branch）。" >&2
      return 1
      ;;
  esac
}

count_backend_main_lines() {
  local mode="$1"
  local base_ref="$2"
  local pathspec=(
    "backend/src/main"
    "backend/pom.xml"
    "backend/config"
    "backend/src/test/resources/architecture"
  )

  local tracked_lines=0
  local numstat=""
  case "$mode" in
    working)
      numstat="$(git diff --numstat HEAD -- "${pathspec[@]}")"
      ;;
    staged)
      numstat="$(git diff --cached --numstat -- "${pathspec[@]}")"
      ;;
    branch)
      numstat="$(git diff --numstat "${base_ref}...HEAD" -- "${pathspec[@]}")"
      ;;
  esac

  if [ -n "$numstat" ]; then
    tracked_lines="$(printf '%s\n' "$numstat" | awk '{
      add = ($1 == "-" ? 0 : $1)
      del = ($2 == "-" ? 0 : $2)
      sum += add + del
    } END { print sum + 0 }')"
  fi

  local untracked_lines=0
  if [ "$mode" = "working" ]; then
    local f
    while IFS= read -r f; do
      [ -z "$f" ] && continue
      if [ -f "$f" ]; then
        local c
        c="$(wc -l < "$f" | tr -d ' ')"
        untracked_lines=$((untracked_lines + c))
      fi
    done < <(git ls-files --others --exclude-standard -- "${pathspec[@]}")
  fi

  echo $((tracked_lines + untracked_lines))
}

is_backend_main_file() {
  local f="$1"
  case "$f" in
    backend/src/main/*|backend/pom.xml|backend/config/*|backend/src/test/resources/architecture/*)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

extract_touched_packages() {
  local files="$1"
  printf '%s\n' "$files" \
    | sed -nE 's#^backend/src/main/java/com/athena/([^/]+)/.*#\1#p' \
    | sort -u
}

join_by_comma() {
  local items="$1"
  if [ -z "$items" ]; then
    echo "none"
    return 0
  fi
  printf '%s\n' "$items" | paste -sd ',' -
}

run_fast_gate() {
  resolve_java_home
  echo "[gate] 使用 JAVA_HOME=${JAVA_HOME:-$(java -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.home/ {print $2; exit}')}"
  echo "[gate] 1/2 执行 Checkstyle 静态检查..."
  mvn -f backend/pom.xml -B checkstyle:check

  echo "[gate] 2/2 执行 ArchUnit 架构与测试策略门禁..."
  mvn -f backend/pom.xml -B test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest -Dcheckstyle.skip=true

  # 预留 frontend 扩展位：后续接入时在此按变更条件执行 npm --prefix frontend run lint && npm --prefix frontend run typecheck
  echo "[gate] 快速静态门禁通过。"
}

run_affected_tests() {
  local mode="$1"
  local base_arg="$2"
  local base_ref
  base_ref="$(detect_base_ref "$base_arg")"

  local changed_files
  changed_files="$(list_changed_files "$mode" "$base_ref")"

  if ! printf '%s\n' "$changed_files" | grep -q '^backend/'; then
    echo "[affected-tests] 变更范围未涉及 backend/，跳过后端测试。"
    return 0
  fi

  local packages
  packages="$(extract_touched_packages "$changed_files")"

  local needs_full_hint=0
  if printf '%s\n' "$changed_files" | grep -qE '^backend/src/main/resources/db/migration/|^backend/src/main/java/com/athena/(common|config|web)/'; then
    needs_full_hint=1
  fi

  if [ "$needs_full_hint" -eq 1 ]; then
    echo "[affected-tests] 提示: 命中公共基础包（common/config/web）或数据库迁移脚本，建议视情况在 CI 或本地运行全量集成测试。"
  fi

  if [ -z "$packages" ]; then
    echo "[affected-tests] 未识别到变更的 com.athena.<pkg> 业务包，执行快速门禁即可。"
    return 0
  fi

  local patterns=""
  local pkg
  while IFS= read -r pkg; do
    [ -z "$pkg" ] && continue
    local p="com.athena.${pkg}.**.*Test"
    if [ -z "$patterns" ]; then
      patterns="$p"
    else
      patterns="${patterns},${p}"
    fi
  done <<< "$packages"

  resolve_java_home
  echo "[affected-tests] 执行受影响包测试: ${patterns}"
  mvn -f backend/pom.xml -B test -Dcheckstyle.skip=true -DfailIfNoTests=false -Dtest="$patterns"
}

run_diff_meta() {
  local mode="$1"
  local base_arg="$2"
  local base_ref
  base_ref="$(detect_base_ref "$base_arg")"
  local branch
  branch="$(git rev-parse --abbrev-ref HEAD)"

  local changed_files
  changed_files="$(list_changed_files "$mode" "$base_ref")"

  local backend_main_files=0
  local backend_test_files=0
  local frontend_files=0
  local high_risk_reasons=""

  add_reason() {
    local reason="$1"
    case ",${high_risk_reasons}," in
      *",${reason},"*) return 0 ;;
    esac
    if [ -z "$high_risk_reasons" ]; then
      high_risk_reasons="$reason"
    else
      high_risk_reasons="${high_risk_reasons},${reason}"
    fi
  }

  local f
  while IFS= read -r f; do
    [ -z "$f" ] && continue

    if is_backend_main_file "$f"; then
      backend_main_files=$((backend_main_files + 1))
    fi

    case "$f" in
      backend/src/test/*)
        backend_test_files=$((backend_test_files + 1))
        ;;
      frontend/*)
        frontend_files=$((frontend_files + 1))
        ;;
    esac

    case "$f" in
      backend/src/main/resources/db/migration/*)
        add_reason "path:db_migration"
        ;;
      backend/src/main/java/com/athena/auth/*)
        add_reason "path:auth"
        ;;
      backend/src/main/java/com/athena/access/*)
        add_reason "path:access"
        ;;
      backend/src/main/java/com/athena/security/*)
        add_reason "path:security"
        ;;
      backend/src/main/java/com/athena/approval/*)
        add_reason "path:approval"
        ;;
      backend/src/main/java/com/athena/sandbox/*)
        add_reason "path:sandbox"
        ;;
      backend/src/main/java/com/athena/run/*)
        add_reason "path:run"
        ;;
      backend/src/main/java/com/athena/graph/*)
        add_reason "path:graph"
        ;;
      backend/src/main/java/com/athena/tool/*)
        add_reason "path:tool"
        ;;
      backend/src/main/java/com/athena/llm/*)
        add_reason "path:llm"
        ;;
      backend/config/checkstyle/*)
        add_reason "path:checkstyle_config"
        ;;
      backend/src/test/resources/architecture/*)
        add_reason "path:architecture_baseline"
        ;;
      backend/pom.xml)
        add_reason "path:backend_pom"
        ;;
    esac
  done <<< "$changed_files"

  local backend_main_lines
  backend_main_lines="$(count_backend_main_lines "$mode" "$base_ref")"

  local raw_packages
  raw_packages="$(extract_touched_packages "$changed_files")"
  local touched_package_count=0
  local touched_packages_fqn=""
  if [ -n "$raw_packages" ]; then
    touched_package_count="$(printf '%s\n' "$raw_packages" | wc -l | tr -d ' ')"
    touched_packages_fqn="$(printf '%s\n' "$raw_packages" | sed 's/^/com.athena./' | paste -sd ',' -)"
  else
    touched_packages_fqn="none"
  fi

  if [ "$backend_main_lines" -gt "$HIGH_RISK_LINE_THRESHOLD" ]; then
    add_reason "lines>${HIGH_RISK_LINE_THRESHOLD}"
  fi
  if [ "$touched_package_count" -ge "$HIGH_RISK_PACKAGE_THRESHOLD" ]; then
    add_reason "packages>=${HIGH_RISK_PACKAGE_THRESHOLD}"
  fi

  local route="SINGLE_REVIEWER"
  if [ -n "$high_risk_reasons" ]; then
    route="MULTI_PERSPECTIVE"
  fi

  echo "MODE=${mode}"
  echo "BASE_REF=${base_ref}"
  echo "BRANCH=${branch}"
  echo "BACKEND_MAIN_FILES=${backend_main_files}"
  echo "BACKEND_MAIN_LINES_CHANGED=${backend_main_lines}"
  echo "BACKEND_TEST_FILES=${backend_test_files}"
  echo "FRONTEND_FILES=${frontend_files}"
  echo "TOUCHED_PACKAGES=${touched_packages_fqn}"
  echo "TOUCHED_PACKAGE_COUNT=${touched_package_count}"
  echo "HIGH_RISK_REASONS=${high_risk_reasons:-none}"
  echo "RECOMMENDED_ROUTE=${route}"
}

install_hooks() {
  if [ -f ".githooks/pre-push" ]; then
    chmod +x .githooks/pre-push
  fi
  git config core.hooksPath .githooks
  echo "[install-hooks] 已设置 core.hooksPath=.githooks"
}

main() {
  local action="fast"
  local mode="working"
  local base_arg=""

  if [ $# -eq 0 ]; then
    run_fast_gate
    return 0
  fi

  case "$1" in
    --fast)
      action="fast"
      shift
      ;;
    --affected-tests)
      action="affected-tests"
      shift
      ;;
    --diff-meta)
      action="diff-meta"
      shift
      ;;
    --install-hooks)
      action="install-hooks"
      shift
      ;;
    --help|-h)
      usage
      return 0
      ;;
    *)
      echo "错误: 未知参数 $1" >&2
      usage >&2
      return 1
      ;;
  esac

  while [ $# -gt 0 ]; do
    case "$1" in
      --mode)
        if [ $# -lt 2 ]; then
          echo "错误: --mode 缺少参数值" >&2
          return 1
        fi
        mode="$2"
        shift 2
        ;;
      --base)
        if [ $# -lt 2 ]; then
          echo "错误: --base 缺少参数值" >&2
          return 1
        fi
        base_arg="$2"
        shift 2
        ;;
      *)
        echo "错误: 未知选项 $1" >&2
        usage >&2
        return 1
        ;;
    esac
  done

  case "$action" in
    fast)
      run_fast_gate
      ;;
    affected-tests)
      run_affected_tests "$mode" "$base_arg"
      ;;
    diff-meta)
      run_diff_meta "$mode" "$base_arg"
      ;;
    install-hooks)
      install_hooks
      ;;
  esac
}

main "$@"
