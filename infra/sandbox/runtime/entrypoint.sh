#!/usr/bin/env bash
set -euo pipefail

export HOME="${HOME:-/tmp}"
export TMPDIR="${TMPDIR:-/tmp}"
export MPLBACKEND="${MPLBACKEND:-Agg}"
export MPLCONFIGDIR="${MPLCONFIGDIR:-/tmp/matplotlib}"
export PYTHONIOENCODING="${PYTHONIOENCODING:-utf-8}"
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"
export NODE_NO_WARNINGS="${NODE_NO_WARNINGS:-1}"

# 1. Reserve container stdout (fd 3) exclusively for the post-execution artifact tar stream
#    and route all script + staging stdout/stderr to container stderr (fd 2) so logs stream live.
exec 3>&1 1>&2

# 2. Stage read-only /sandbox-in into quota-enforced tmpfs /workspace (fail explicitly on any error)
mkdir -p /workspace/inputs /workspace/outputs /tmp/matplotlib
if [[ -d /sandbox-in ]] && [[ -n "$(ls -A /sandbox-in 2>/dev/null)" ]]; then
  if ! cp -RP /sandbox-in/. /workspace/; then
    echo "sandbox_staging_failed: failed to copy input files into /workspace"
    exec 3>&-
    exit 125
  fi
  if ! chmod -R u+rwX /workspace; then
    echo "sandbox_staging_failed: failed to adjust permissions in /workspace"
    exec 3>&-
    exit 125
  fi
fi
mkdir -p /workspace/inputs /workspace/outputs /tmp/matplotlib

RUNTIME="${ATHENA_SANDBOX_RUNTIME:-auto}"
ENTRYPOINT="${ATHENA_SANDBOX_ENTRYPOINT:-}"

if [[ -z "$ENTRYPOINT" ]]; then
  echo "sandbox_entrypoint_missing"
  exec 3>&-
  exit 2
fi

if [[ "$ENTRYPOINT" == /* ]] || [[ "$ENTRYPOINT" == *\\* ]] || [[ "$ENTRYPOINT" == *:* ]]; then
  echo "sandbox_entrypoint_invalid: $ENTRYPOINT"
  exec 3>&-
  exit 2
fi

case "/$ENTRYPOINT/" in
  */../*|*/./*|*//*)
    echo "sandbox_entrypoint_invalid: $ENTRYPOINT"
    exec 3>&-
    exit 2
    ;;
esac

TARGET="$(realpath -m "/workspace/$ENTRYPOINT")"
case "$TARGET" in
  /workspace/*)
    ;;
  *)
    echo "sandbox_entrypoint_outside_workspace: $ENTRYPOINT"
    exec 3>&-
    exit 2
    ;;
esac

if [[ ! -f "$TARGET" ]]; then
  echo "sandbox_script_missing: $ENTRYPOINT"
  exec 3>&-
  exit 2
fi

cd /workspace

dispatch_runtime="$RUNTIME"
if [[ "$dispatch_runtime" == "auto" ]]; then
  lower_target="${TARGET,,}"
  case "$lower_target" in
    *.py)
      dispatch_runtime="python"
      ;;
    *.sh|*.bash)
      dispatch_runtime="bash"
      ;;
    *.js|*.mjs|*.cjs)
      dispatch_runtime="node"
      ;;
    *)
      dispatch_runtime="bash"
      ;;
  esac
fi

set +e
case "$dispatch_runtime" in
  python)
    python3 -u -- "$TARGET" 3>&-
    RC=$?
    ;;
  bash)
    bash -- "$TARGET" 3>&-
    RC=$?
    ;;
  sh)
    sh -- "$TARGET" 3>&-
    RC=$?
    ;;
  node)
    node -- "$TARGET" 3>&-
    RC=$?
    ;;
  *)
    echo "sandbox_runtime_unsupported: $RUNTIME"
    RC=2
    ;;
esac
set -e

# 3. Stream bounded regular files from /workspace/outputs as an uncompressed tar archive to fd 3.
python3 -I /usr/local/bin/collect_outputs.py >&3 3>&- || true
exec 3>&-
exit "$RC"
