#!/usr/bin/env bash
set -euo pipefail

TARGET="${1:-}"
BRANCH_NAME="$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo "DETACHED")"
DIFF_RANGE=""
SCOPE_LABEL=""

if [ -n "$TARGET" ]; then
  if [[ "$TARGET" == *..* ]]; then
    DIFF_RANGE="$TARGET"
    SCOPE_LABEL="$TARGET"
  else
    DIFF_RANGE="${TARGET}...HEAD"
    SCOPE_LABEL="${TARGET}...HEAD"
  fi
else
  if ! git diff --quiet HEAD -- 2>/dev/null || ! git diff --cached --quiet -- 2>/dev/null; then
    DIFF_RANGE="HEAD"
    SCOPE_LABEL="working-tree (staged + unstaged) vs HEAD"
  elif git show-ref --verify --quiet refs/heads/main; then
    DIFF_RANGE="main...HEAD"
    SCOPE_LABEL="main...HEAD"
  elif git show-ref --verify --quiet refs/heads/master; then
    DIFF_RANGE="master...HEAD"
    SCOPE_LABEL="master...HEAD"
  elif git rev-parse --verify --quiet HEAD~1 >/dev/null 2>&1; then
    DIFF_RANGE="HEAD~1..HEAD"
    SCOPE_LABEL="HEAD~1..HEAD"
  else
    DIFF_RANGE="HEAD"
    SCOPE_LABEL="HEAD (no parent commit)"
  fi
fi

echo "=== REVIEW_SCOPE ==="
echo "BRANCH: ${BRANCH_NAME}"
echo "RANGE: ${SCOPE_LABEL}"

UNTRACKED_FILES="$(git ls-files --others --exclude-standard)"
CHANGED_STATUS="$(git diff --name-status "$DIFF_RANGE" -- 2>/dev/null || true)"

if [ -z "$CHANGED_STATUS" ] && [ -z "$UNTRACKED_FILES" ]; then
  echo ""
  echo "=== DIFF_STATS ==="
  echo "FILES_CHANGED: 0"
  echo "INSERTIONS: 0"
  echo "DELETIONS: 0"
  echo "SIZE_GATE: EMPTY"
  echo ""
  echo "=== DETECTED_DOMAINS ==="
  echo "NONE"
  echo ""
  echo "=== QUICK_PRECHECK ==="
  echo "NONE"
  echo ""
  echo "=== CHANGED_FILES ==="
  echo "NONE"
  exit 0
fi

NUMSTAT_OUTPUT="$(git diff --numstat "$DIFF_RANGE" -- 2>/dev/null || true)"
STATS_SUMMARY="$(printf '%s\n' "$NUMSTAT_OUTPUT" | awk '
  BEGIN { files=0; ins=0; del=0 }
  NF >= 3 {
    files++
    if ($1 ~ /^[0-9]+$/) ins += $1
    if ($2 ~ /^[0-9]+$/) del += $2
  }
  END { printf "%d %d %d\n", files, ins, del }
')"

FILES_CHANGED="$(printf '%s' "$STATS_SUMMARY" | awk '{print $1}')"
INSERTIONS="$(printf '%s' "$STATS_SUMMARY" | awk '{print $2}')"
DELETIONS="$(printf '%s' "$STATS_SUMMARY" | awk '{print $3}')"
TOTAL_LINES=$((INSERTIONS + DELETIONS))

if [ "$TOTAL_LINES" -gt 400 ]; then
  SIZE_GATE="EXCEEDS_400_LINES"
else
  SIZE_GATE="PASS"
fi

echo ""
echo "=== DIFF_STATS ==="
git diff --stat "$DIFF_RANGE" -- 2>/dev/null || true
echo "FILES_CHANGED: ${FILES_CHANGED}"
echo "INSERTIONS: ${INSERTIONS}"
echo "DELETIONS: ${DELETIONS}"
echo "TOTAL_CHANGED_LINES: ${TOTAL_LINES}"
echo "SIZE_GATE: ${SIZE_GATE}"

CHANGED_PATHS="$(git diff --name-only "$DIFF_RANGE" -- 2>/dev/null || true)"
if [ -n "$UNTRACKED_FILES" ]; then
  if [ -n "$CHANGED_PATHS" ]; then
    CHANGED_PATHS="${CHANGED_PATHS}"$'\n'"${UNTRACKED_FILES}"
  else
    CHANGED_PATHS="${UNTRACKED_FILES}"
  fi
fi

echo ""
echo "=== DETECTED_DOMAINS ==="
DOMAINS_FOUND=0

if printf '%s\n' "$CHANGED_PATHS" | grep -Eiq '(^|/)(backend|server|api|app|db|migrations|models|services|repositories)/|\.(py|go|java|rs|rb|php|sql)$'; then
  echo "- 后端与数据层"
  DOMAINS_FOUND=1
fi

if printf '%s\n' "$CHANGED_PATHS" | grep -Eiq '(^|/)(frontend|client|web|ui|components|pages|hooks|styles)/|\.(ts|tsx|js|jsx|vue|svelte|css|scss)$'; then
  echo "- 前端与客户端"
  DOMAINS_FOUND=1
fi

if printf '%s\n' "$CHANGED_PATHS" | grep -Eiq '(^|/)(mcp_servers|agents|agent|llm|prompts|eval|rag|knowledge|memory)/|prompt|llm|agent|mcp'; then
  echo "- AI/LLM 与 Agent"
  DOMAINS_FOUND=1
fi

if printf '%s\n' "$CHANGED_PATHS" | grep -Eiq '(^|/)(infra|deploy|k8s|helm|terraform|\.github|docker)|compose\.ya?ml$|Dockerfile|\.ya?ml$|\.tf$|\.sh$'; then
  echo "- 基础设施与发布"
  DOMAINS_FOUND=1
fi

if printf '%s\n' "$CHANGED_PATHS" | grep -Eiq '\.(md|mdx|txt)$|^docs/'; then
  if [ "$DOMAINS_FOUND" -eq 0 ]; then
    echo "- 纯文档/配置"
    DOMAINS_FOUND=1
  fi
fi

if [ "$DOMAINS_FOUND" -eq 0 ]; then
  echo "- 通用代码"
fi

echo ""
echo "=== QUICK_PRECHECK ==="
ADDED_LINES="$(git diff -U0 "$DIFF_RANGE" -- 2>/dev/null | grep -E '^\+[^+]' || true)"
PRECHECK_HITS=0

DEBUG_HITS="$(printf '%s\n' "$ADDED_LINES" | grep -En 'breakpoint\(|pdb\.set_trace|console\.log\(|debugger;' | head -n 20 || true)"
if [ -n "$DEBUG_HITS" ]; then
  echo "[调试残留提示]"
  printf '%s\n' "$DEBUG_HITS"
  PRECHECK_HITS=1
fi

SECRET_HITS="$(printf '%s\n' "$ADDED_LINES" | grep -En 'PRIVATE KEY|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{20,}|ghp_[A-Za-z0-9]{20,}' | head -n 20 || true)"
if [ -n "$SECRET_HITS" ]; then
  echo "[疑似敏感凭证提示]"
  printf '%s\n' "$SECRET_HITS"
  PRECHECK_HITS=1
fi

if [ "$PRECHECK_HITS" -eq 0 ]; then
  echo "NONE"
fi

echo ""
echo "=== CHANGED_FILES ==="
if [ -n "$CHANGED_STATUS" ]; then
  printf '%s\n' "$CHANGED_STATUS"
fi
if [ -n "$UNTRACKED_FILES" ]; then
  printf '%s\n' "$UNTRACKED_FILES" | sed 's/^/?\t/'
fi
