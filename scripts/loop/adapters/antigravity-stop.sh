#!/usr/bin/env bash
# Thin Antigravity Stop hook adapter -> scripts/loop/verify.sh fast
# Always exits 0 and emits valid camelCase JSON on stdout.
set -uo pipefail

if ! command -v python3 >/dev/null 2>&1; then
  printf '{"decision":"allow"}\n'
  exit 0
fi

tmp_dir="${TMPDIR:-/tmp}"
payload_file="$(mktemp "${tmp_dir%/}/loop-payload-XXXXXX" 2>/dev/null || true)"
if [[ -z "$payload_file" ]]; then
  printf '{"decision":"allow"}\n'
  exit 0
fi
trap 'rm -f "$payload_file"' EXIT
cat >"$payload_file" 2>/dev/null || true

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
default_root="$(cd "${script_dir}/../../.." && pwd)"

if ! python3 - "$default_root" "$payload_file" <<'PY'
import hashlib
import json
import os
import subprocess
import sys
import tempfile

default_root = sys.argv[1]
payload_path = sys.argv[2]

def emit(decision, reason=None):
    out = {"decision": decision}
    if reason:
        out["reason"] = reason
    print(json.dumps(out))
    sys.exit(0)

try:
    with open(payload_path, "r", encoding="utf-8", errors="replace") as f:
        raw_payload = f.read()
    data = json.loads(raw_payload) if raw_payload.strip() else {}
except Exception:
    emit("allow")

if os.environ.get("LOOP_SKIP") == "1":
    print("[loop] skipped via LOOP_SKIP=1", file=sys.stderr)
    emit("allow")

# Only trigger on normal turn completion when fully idle.
term_reason = data.get("terminationReason", "NO_TOOL_CALL")
if term_reason and term_reason != "NO_TOOL_CALL":
    emit("allow")
if data.get("fullyIdle") is False:
    emit("allow")

cwd = data.get("cwd") or default_root
verify_sh = os.path.join(cwd, "scripts", "loop", "verify.sh")
if not os.path.isfile(verify_sh):
    verify_sh = os.path.join(default_root, "scripts", "loop", "verify.sh")
    cwd = default_root
if not os.path.isfile(verify_sh):
    emit("allow")

max_attempts = int(os.environ.get("LOOP_MAX_ATTEMPTS", "3") or "3")
conv_id = str(data.get("conversationId") or "default")
continuation_active = bool(data.get("continuationActive", False))

state_root = os.environ.get("LOOP_STATE_DIR") or os.path.join(tempfile.gettempdir(), "loop-state")
os.makedirs(state_root, exist_ok=True)
repo_hash = hashlib.sha256(os.path.abspath(cwd).encode("utf-8")).hexdigest()[:12]
safe_conv = "".join(c if c.isalnum() or c in "-_" else "_" for c in conv_id)[:64]
state_path = os.path.join(state_root, f"agy-{repo_hash}-{safe_conv}.json")

def load_attempts():
    try:
        with open(state_path, "r", encoding="utf-8") as f:
            return int(json.load(f).get("attempts", 0))
    except Exception:
        return 0

def save_attempts(val):
    try:
        with open(state_path, "w", encoding="utf-8") as f:
            json.dump({"attempts": val}, f)
    except Exception:
        pass

def clear_state():
    try:
        if os.path.exists(state_path):
            os.remove(state_path)
    except Exception:
        pass

# Reset counter when starting a fresh user turn (not already inside forced continuation).
attempts = load_attempts() if continuation_active else 0

if attempts >= max_attempts:
    print(f"[loop] ESCALATION: max_attempts ({max_attempts}) already reached; allowing stop.", file=sys.stderr)
    clear_state()
    emit("allow")

proc = subprocess.run(
    ["bash", verify_sh, "fast"],
    cwd=cwd,
    capture_output=True,
    text=True,
    encoding="utf-8",
    errors="replace",
)

if proc.returncode == 0:
    clear_state()
    emit("allow")

attempts += 1
output = ((proc.stderr or "") + "\n" + (proc.stdout or "")).strip()
if len(output) > 3000:
    output = output[:1500] + "\n... (truncated) ...\n" + output[-1400:]

if attempts < max_attempts:
    save_attempts(attempts)
    reason = (
        f"Loop verification failed (attempt {attempts}/{max_attempts}). "
        f"Fix the issues below before finishing:\n\n{output}"
    )
    emit("continue", reason)

# Circuit breaker reached: stop forcing continuation and escalate loudly to stderr.
clear_state()
escalation = (
    f"[loop] ESCALATION: verification still failing after {attempts}/{max_attempts} attempts. "
    f"Stopping automatic retries — human review required.\n{output}"
)
print(escalation, file=sys.stderr)
emit("allow")
PY
then
  printf '{"decision":"allow"}\n'
fi
exit 0
