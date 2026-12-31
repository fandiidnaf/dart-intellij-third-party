#!/usr/bin/env bash
# Compact command runner for Loop Engineering verification gates.
# Usage: bash scripts/loop/compact.sh <label> -- <command> [args...]
# Respects LOOP_VERBOSE=1 to print full output on failure.
set -uo pipefail

if [[ $# -lt 3 ]]; then
  echo "Usage: compact.sh <label> -- <command> [args...]" >&2
  exit 2
fi

label="$1"
shift
if [[ "$1" != "--" ]]; then
  echo "Usage: compact.sh <label> -- <command> [args...]" >&2
  exit 2
fi
shift

tmp_dir="${TMPDIR:-/tmp}"
tmp_log="$(mktemp "${tmp_dir%/}/loop-log-XXXXXX")"

now_ms() {
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import time; print(int(time.time() * 1000))'
  else
    echo "$((SECONDS * 1000))"
  fi
}

start_ms="$(now_ms)"
"$@" >"$tmp_log" 2>&1
rc=$?
end_ms="$(now_ms)"
elapsed_ms=$((end_ms - start_ms))
(( elapsed_ms < 0 )) && elapsed_ms=0
elapsed_fmt="$(python3 -c "print(f'{${elapsed_ms}/1000:.2f}s')" 2>/dev/null || echo "${elapsed_ms}ms")"

if [[ $rc -eq 0 ]]; then
  rm -f "$tmp_log"
  if [[ "${LOOP_QUIET_PASS:-0}" != "1" ]]; then
    echo "[loop] PASS: ${label} (${elapsed_fmt})"
  fi
  exit 0
fi

echo "[loop] FAIL: ${label} (exit ${rc}, ${elapsed_fmt})" >&2
if [[ "${LOOP_VERBOSE:-0}" == "1" ]]; then
  cat "$tmp_log" >&2
  echo "[loop] Full log: ${tmp_log}" >&2
  exit "$rc"
fi

if command -v python3 >/dev/null 2>&1; then
  python3 - "$tmp_log" <<'PY' >&2
import re, sys

path = sys.argv[1]
ansi = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
interesting = re.compile(
    r"(^\s*\[anti_gaming\]|error|exception|failed|failure|assertion|traceback|warning:|"
    r"^\s*at\s+|^[ew]:\s+|expected|actual|not ok|#\s*fail|>\s*task\s|"
    r"build failed|syntax error|cannot find|unresolved|mismatch|"
    r"^\s*\[loop\]|:\d+:\d*|:\d+:)",
    re.IGNORECASE,
)

with open(path, "r", encoding="utf-8", errors="replace") as f:
    raw_lines = [ansi.sub("", line.rstrip("\r\n")) for line in f]

# Strip blank spam lines while keeping structure.
lines = [l for l in raw_lines if l.strip()]
matched = []
for idx, line in enumerate(lines):
    if interesting.search(line):
        matched.append(line)

selected = matched if matched else lines[-60:]
if len(selected) > 90:
    selected = selected[:50] + ["... (output truncated) ..."] + selected[-39:]

out = "\n".join(selected)
if len(out) > 4096:
    out = out[:2000] + "\n... (byte limit truncated) ...\n" + out[-1950:]

if out:
    print(out)
PY
else
  tail -n 90 "$tmp_log" >&2
fi

echo "[loop] Full log: ${tmp_log} (rerun with LOOP_VERBOSE=1 for full output)" >&2
exit "$rc"
