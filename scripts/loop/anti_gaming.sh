#!/usr/bin/env bash
# Diff-scoped anti-reward-hacking, styleguide, vendor-path, and secret scanner.
# Usage: bash scripts/loop/anti_gaming.sh [--mode fast|commit|full] [--warn-only]
#
# Strictly separated overrides:
#   LOOP_ALLOW_SUPPRESS=1      Allow newly added lint/type suppressions & style rules only
#   LOOP_ALLOW_TEST_REMOVAL=1  Allow test skips or net assertion deletions only
#   LOOP_ALLOW_VENDOR_EDIT=1   Allow direct edits to generated/vendored paths only
#   LOOP_ALLOW_SECRET_FP=1     Last-resort override for verified false-positive secret ONLY
#                              (never bypassed by any other override flag)
set -euo pipefail

mode="commit"
warn_only=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode)
      mode="${2:-commit}"
      shift 2
      ;;
    --warn-only)
      warn_only=1
      shift
      ;;
    -h|--help)
      echo "Usage: anti_gaming.sh [--mode fast|commit|full] [--warn-only]"
      exit 0
      ;;
    *)
      echo "[anti_gaming] Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  echo "[anti_gaming] WARN: not inside a git repository; skipping." >&2
  exit 0
fi

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"

if ! command -v python3 >/dev/null 2>&1; then
  echo "[anti_gaming] ERROR: python3 is required for anti_gaming.sh." >&2
  exit 1
fi

python3 - "$mode" "$warn_only" <<'PY'
import os
import re
import shutil
import subprocess
import sys

mode = sys.argv[1]
warn_only = sys.argv[2] == "1"

allow_suppress = os.environ.get("LOOP_ALLOW_SUPPRESS") == "1"
allow_test_removal = os.environ.get("LOOP_ALLOW_TEST_REMOVAL") == "1"
allow_vendor_edit = os.environ.get("LOOP_ALLOW_VENDOR_EDIT") == "1"
allow_secret_fp = os.environ.get("LOOP_ALLOW_SECRET_FP") == "1"
is_ci = os.environ.get("CI", "").lower() == "true" or os.environ.get("GITHUB_ACTIONS", "").lower() == "true"

def run_git(*args, check=False):
    return subprocess.run(
        ["git", *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=check,
    )

def commit_exists(ref):
    if not ref:
        return False
    r = run_git("rev-parse", "--verify", "--quiet", f"{ref}^{{commit}}")
    return r.returncode == 0

def head_exists():
    return commit_exists("HEAD")

def is_all_zero_sha(s):
    return bool(s) and bool(re.fullmatch(r"0+", s))

def resolve_full_base():
    explicit = os.environ.get("LOOP_BASE_SHA") or os.environ.get("GITHUB_BASE_SHA") or ""
    head_sha = run_git("rev-parse", "HEAD^{commit}").stdout.strip()
    if explicit:
        if is_all_zero_sha(explicit):
            print(f"[anti_gaming] WARN: explicit base SHA is all-zero ({explicit}); trying fallbacks.", file=sys.stderr)
        elif commit_exists(explicit):
            if run_git("rev-parse", f"{explicit}^{{commit}}").stdout.strip() == head_sha:
                return ("empty", None)
            return ("range", f"{explicit}...HEAD")
        else:
            print(f"[anti_gaming] WARN: explicit base SHA '{explicit}' is unreachable (missing commit? check fetch-depth: 0); trying fallbacks.", file=sys.stderr)

    candidates = []
    base_ref = os.environ.get("GITHUB_BASE_REF", "")
    if base_ref:
        candidates.append(f"origin/{base_ref}")
    candidates.extend(["@{upstream}", "origin/main", "main"])

    for cand in candidates:
        if commit_exists(cand):
            if run_git("rev-parse", f"{cand}^{{commit}}").stdout.strip() == head_sha:
                return ("empty", None)
            return ("range", f"{cand}...HEAD")

    if is_ci:
        if commit_exists("HEAD~1"):
            print("[anti_gaming] WARN: no remote base ref resolved in CI; falling back to HEAD~1...HEAD.", file=sys.stderr)
            return ("range", "HEAD~1...HEAD")
        print("[anti_gaming] WARN: single-commit CI checkout and no base ref resolved; skipping diff scan.", file=sys.stderr)
        return ("empty", None)

    return ("working", None)

full_base_kind, full_base_spec = (resolve_full_base() if mode == "full" else (None, None))

def get_changed_files_and_diff():
    if mode == "full":
        if full_base_kind == "empty":
            return [], "", []
        if full_base_kind == "range":
            names = [l.rstrip("\r") for l in run_git("diff", "--name-only", "--diff-filter=ACMRD", full_base_spec).stdout.splitlines() if l.strip()]
            diff_text = run_git("diff", "-U0", "--diff-filter=ACMRD", full_base_spec).stdout
            return names, diff_text, []
        # Fallback to working tree locally.

    has_head = head_exists()
    if mode == "commit":
        staged_names = [l.rstrip("\r") for l in run_git("diff", "--cached", "--name-only", "--diff-filter=ACMRD").stdout.splitlines() if l.strip()]
        if staged_names:
            diff_text = run_git("diff", "--cached", "-U0", "--diff-filter=ACMRD").stdout
            return staged_names, diff_text, []

    untracked = [l.rstrip("\r") for l in run_git("ls-files", "--others", "--exclude-standard").stdout.splitlines() if l.strip()]
    if has_head:
        names = [l.rstrip("\r") for l in run_git("diff", "--name-only", "--diff-filter=ACMRD", "HEAD").stdout.splitlines() if l.strip()]
        diff_text = run_git("diff", "-U0", "--diff-filter=ACMRD", "HEAD").stdout
    else:
        names = [l.rstrip("\r") for l in run_git("diff", "--cached", "--name-only", "--diff-filter=ACMRD").stdout.splitlines() if l.strip()]
        diff_text = run_git("diff", "--cached", "-U0", "--diff-filter=ACMRD").stdout

    all_names = sorted(set(names + untracked))
    return all_names, diff_text, untracked

changed_files, diff_text, untracked_files = get_changed_files_and_diff()
if not changed_files:
    sys.exit(0)

# Parse added and removed lines per file from unified diff (-U0).
added_by_file = {}
removed_by_file = {}
current_file = None
pending_deleted_file = None
current_line = 0
hunk_re = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")

for raw in diff_text.splitlines():
    line = raw.rstrip("\r")
    if line.startswith("--- a/"):
        pending_deleted_file = line[6:]
        continue
    if line.startswith("+++ b/"):
        current_file = line[6:]
        pending_deleted_file = None
        added_by_file.setdefault(current_file, [])
        removed_by_file.setdefault(current_file, [])
        continue
    if line.startswith("+++ /dev/null"):
        current_file = pending_deleted_file
        pending_deleted_file = None
        if current_file:
            removed_by_file.setdefault(current_file, [])
        continue
    m = hunk_re.match(line)
    if m:
        current_line = int(m.group(1))
        continue
    if current_file is None:
        continue
    if line.startswith("+") and not line.startswith("+++"):
        added_by_file[current_file].append((current_line, line[1:]))
        current_line += 1
    elif line.startswith("-") and not line.startswith("---"):
        removed_by_file[current_file].append(line[1:])

# Include untracked text files as added lines.
for rel in untracked_files:
    if not os.path.isfile(rel):
        continue
    try:
        if os.path.getsize(rel) > 1024 * 1024:
            continue
        with open(rel, "rb") as fb:
            chunk = fb.read()
        if b"\x00" in chunk[:8192]:
            continue
        text = chunk.decode("utf-8", errors="replace")
    except OSError:
        continue
    added_by_file.setdefault(rel, [])
    for idx, line in enumerate(text.splitlines(), start=1):
        added_by_file[rel].append((idx, line.rstrip("\r")))

# Findings buckets: (category, severity, file, line, message)
findings = []

def add_finding(category, file_path, line_no, message, is_block=True):
    sev = "WARN" if (warn_only or not is_block) else "BLOCK"
    findings.append((category, sev, file_path, line_no, message))

def is_test_file(p):
    pl = p.lower()
    return (
        "/src/test/" in pl
        or pl.endswith(("test.java", "test.kt", ".test.js", ".test.ts", "_test.dart", "_test.py"))
        or os.path.basename(pl).startswith("test_")
    )

def is_doc_or_meta(p):
    return p.endswith((".md", ".txt", ".rst")) or p in (
        "scripts/loop/anti_gaming.sh",
        "scripts/loop/review-prompt.md",
    )

def is_generated_or_vendor(p):
    return (
        p.startswith("third_party/gen/")
        or p.startswith("third_party/thirdPartySrc/analysisServer/org/dartlang/analysis/server/protocol/")
        or p.startswith("third_party/thirdPartySrc/platform-lsp/")
    )

def is_shell_tool_file(p):
    return (
        p == "scripts/loop/anti_gaming.sh"
        or p.startswith(("tool/", "third_party/tool/", "scripts/loop/", ".githooks/", ".agents/skills/"))
    ) and (p.endswith(".sh") or p.startswith(".githooks/"))

# --- 1. Vendored / generated file guard ---
changed_set = set(changed_files)
has_patch_py = ".agents/skills/patch-copied-lsp-sources/scripts/patch.py" in changed_set
for p in changed_files:
    if p.startswith("third_party/gen/"):
        if not allow_vendor_edit:
            add_finding("vendor", p, 0, "Direct edit to generated directory third_party/gen/ (edit generator inputs or set LOOP_ALLOW_VENDOR_EDIT=1).")
    elif p.startswith("third_party/thirdPartySrc/analysisServer/org/dartlang/analysis/server/protocol/"):
        if not allow_vendor_edit:
            add_finding("vendor", p, 0, "Direct edit to upstream generated protocol file (use generator or LOOP_ALLOW_VENDOR_EDIT=1).")
    elif p.startswith("third_party/thirdPartySrc/platform-lsp/") and not has_patch_py:
        if not allow_vendor_edit:
            add_finding("vendor", p, 0, "Direct edit to vendored platform-lsp without updating patch.py (or set LOOP_ALLOW_VENDOR_EDIT=1).")

# --- 2. Secret patterns (NEVER disabled by suppress/test/vendor overrides) ---
secret_patterns = [
    ("AWS Access Key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("GitHub Token", re.compile(r"\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\b")),
    ("Google API Key", re.compile(r"\bAIza[0-9A-Za-z_-]{35}\b")),
    ("Slack Token", re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b")),
    ("API Secret Token", re.compile(r"\bsk-[A-Za-z0-9_-]{24,}\b")),
    ("Private Key Block", re.compile(r"-----BEGIN (?:RSA |DSA |EC |OPENSSH |PGP )?PRIVATE KEY-----")),
    ("Hardcoded Credential", re.compile(r"""(?i)\b(?:api[_-]?key|secret[_-]?key|auth[_-]?token|access[_-]?token|password)\b\s*[:=]\s*["']([^"'\s]{12,})["']""")),
]
placeholder_re = re.compile(r"(?i)(example|placeholder|changeme|dummy|your[_-]|xxxx|\$\{|<.*>|test[_-]?key|fake)")

# --- 3. Lint/type suppression patterns ---
suppress_patterns = [
    re.compile(r"@Suppress\s*\("),
    re.compile(r"@SuppressWarnings\b"),
    re.compile(r"\beslint-disable\b"),
    re.compile(r"@ts-(?:ignore|nocheck|expect-error)\b"),
    re.compile(r"#\s*noqa\b"),
    re.compile(r"#\s*type:\s*ignore\b"),
    re.compile(r"//\s*nolint\b"),
    re.compile(r"#\[allow\("),
]

# --- 4. Test weakening / skipping patterns ---
skip_patterns = [
    re.compile(r"@Ignore\b"),
    re.compile(r"@Disabled\b"),
    re.compile(r"\.(?:skip|only)\s*\("),
    re.compile(r"\b(?:xit|xdescribe|it\.todo)\s*\("),
    re.compile(r"@pytest\.mark\.skip\b"),
    re.compile(r"\bt\.Skip\s*\("),
    re.compile(r"#\[ignore\]"),
]
assertion_re = re.compile(r"\b(?:assert[A-Z]\w*|assert|fail|expect)\s*\(")

# --- 5. Styleguide & shell portability patterns ---
sysout_re = re.compile(r"\bSystem\.(?:out|err)\.println\s*\(")
kotlin_bang_re = re.compile(r"[^=!<>!]!!(?![=])")
bsd_sed_re = re.compile(r"""\bsed\s+-i\s+(?:''|"")""")
gnu_sed_re = re.compile(r"\bsed\s+-i(?:\s|$)(?!\.bak\b)")
grep_perl_re = re.compile(r"\bgrep\s+(?:-[A-Za-z]*P|--perl-regexp)\b")

for p, added_lines in sorted(added_by_file.items()):
    doc_or_meta = is_doc_or_meta(p)
    gen_or_vendor = is_generated_or_vendor(p)
    test_file = is_test_file(p)
    shell_tool = is_shell_tool_file(p)

    for line_no, text in added_lines:
        # 2. Secret scan runs on ALL files (even docs/tests/scripts) unless explicitly inline-ignored.
        if "loop:allow-secret-fp" not in text:
            for name, pat in secret_patterns:
                m = pat.search(text)
                if m:
                    if name == "Hardcoded Credential" and placeholder_re.search(m.group(1)):
                        continue
                    if allow_secret_fp:
                        print(f"[anti_gaming] WARN (LOOP_ALLOW_SECRET_FP=1): {p}:{line_no} possible {name}", file=sys.stderr)
                    else:
                        add_finding("secret", p, line_no, f"Possible secret ({name}). Remove it or use .gitleaksignore / '# loop:allow-secret-fp' for verified false positives.")
                    break

        if doc_or_meta or gen_or_vendor:
            continue

        # 3. Suppressions
        if not allow_suppress and "loop:allow-suppress" not in text:
            for pat in suppress_patterns:
                if pat.search(text):
                    add_finding("suppress", p, line_no, f"Added lint/type suppression matching '{pat.pattern}' (override with LOOP_ALLOW_SUPPRESS=1 if justified).")
                    break

        # 4. Test skips
        if test_file and not allow_test_removal and "loop:allow-test-removal" not in text:
            for pat in skip_patterns:
                if pat.search(text):
                    add_finding("test", p, line_no, f"Added test skip/focus pattern '{pat.pattern}' (override with LOOP_ALLOW_TEST_REMOVAL=1 for intentional refactors).")
                    break

        # 5a. Plugin source styleguide rules (non-test Java/Kotlin)
        if p.startswith("third_party/src/main/") and not test_file and not allow_suppress and "loop:allow-style" not in text:
            stripped = text.lstrip()
            if not stripped.startswith(("//", "*", "/*")):
                if p.endswith((".java", ".kt")) and sysout_re.search(text):
                    add_finding("style", p, line_no, "Use IntelliJ Logger or PluginLogger instead of System.out/err.println (styleguide).")
                if p.endswith(".kt"):
                    no_strings = re.sub(r'"(?:\\.|[^"\\])*"', '""', text)
                    no_comment = no_strings.split("//", 1)[0]
                    if kotlin_bang_re.search(no_comment):
                        add_finding("style", p, line_no, "Avoid Kotlin non-null assertion '!!' (use ?., ?:, or null check per styleguide).")

        # 5b. Shell portability rules
        if shell_tool and not allow_suppress and "loop:allow-style" not in text:
            stripped = text.lstrip()
            if not stripped.startswith("#"):
                if bsd_sed_re.search(text):
                    add_finding("portability", p, line_no, "Avoid BSD-only `sed -i ''`; use `sed -i.bak ... && rm ....bak` or a temp file.")
                elif gnu_sed_re.search(text):
                    add_finding("portability", p, line_no, "Avoid GNU-only bare `sed -i`; use `sed -i.bak ... && rm ....bak` or a temp file.")
                if grep_perl_re.search(text):
                    add_finding("portability", p, line_no, "Avoid GNU-only `grep -P` (missing on macOS); use python3 or POSIX ERE.")

# 4b. Net assertion deletion check per test file
if not allow_test_removal:
    for p, removed_lines in sorted(removed_by_file.items()):
        if not is_test_file(p) or is_generated_or_vendor(p):
            continue
        rem_count = sum(1 for l in removed_lines if assertion_re.search(l))
        add_count = sum(1 for _, l in added_by_file.get(p, []) if assertion_re.search(l))
        net_deleted = rem_count - add_count
        if net_deleted >= 2:
            add_finding("test", p, 0, f"Net deletion of {net_deleted} assertion line(s) (removed={rem_count}, added={add_count}). Override with LOOP_ALLOW_TEST_REMOVAL=1 if intentional.")

# Optional gitleaks integration if installed later
if shutil.which("gitleaks") and not allow_secret_fp:
    cmd = None
    if mode == "full":
        if full_base_kind == "range" and full_base_spec:
            base_ref = full_base_spec.split("...", 1)[0]
            mb = run_git("merge-base", base_ref, "HEAD").stdout.strip()
            log_range = f"{mb}..HEAD" if mb else f"{base_ref}..HEAD"
            cmd = ["gitleaks", "detect", "--no-banner", "--redact", f"--log-opts={log_range}"]
        elif full_base_kind == "working":
            cmd = ["gitleaks", "protect", "--no-banner", "--redact"]
    else:
        cmd = ["gitleaks", "protect", "--no-banner", "--redact"]
        if mode == "commit" and run_git("diff", "--cached", "--name-only").stdout.strip():
            cmd.append("--staged")
    if cmd is not None:
        gl = subprocess.run(cmd, capture_output=True, text=True)
        if gl.returncode != 0:
            add_finding("secret", "<gitleaks>", 0, "gitleaks detected a potential secret. Inspect with `gitleaks protect --staged`.")

if not findings:
    sys.exit(0)

block_count = sum(1 for _, sev, _, _, _ in findings if sev == "BLOCK")
for category, sev, p, line_no, msg in findings:
    loc = f"{p}:{line_no}" if line_no > 0 else p
    print(f"[anti_gaming] {sev} [{category}] {loc} — {msg}", file=sys.stderr)

if block_count > 0:
    print(f"[anti_gaming] {block_count} blocking issue(s) found (total={len(findings)}).", file=sys.stderr)
    sys.exit(1)

print(f"[anti_gaming] {len(findings)} warning(s) reported.", file=sys.stderr)
sys.exit(0)
PY
