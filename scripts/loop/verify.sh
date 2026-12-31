#!/usr/bin/env bash
# Core agent-agnostic verification entrypoint for dart-intellij-third-party.
# Tier: Strict (blocking anti-gaming on fast/commit, review-marker gate on commit).
#
# Usage:
#   bash scripts/loop/verify.sh fast           # Diff-scoped rapid checks (target <= 20s)
#   bash scripts/loop/verify.sh commit         # Staged/diff checks + secret scan + review-marker gate
#   bash scripts/loop/verify.sh full           # Full verification suite (pre-push / CI)
#   bash scripts/loop/verify.sh mark-reviewed  # Record fresh-context review approval for current diff
#   bash scripts/loop/verify.sh status         # Show detected tools and active gates
#
# Strictly separated overrides:
#   LOOP_SKIP=1                Bypass hook for emergency WIP step (prints loud notice)
#   LOOP_ALLOW_SUPPRESS=1      Allow newly added lint/type suppressions & style rules only
#   LOOP_ALLOW_TEST_REMOVAL=1  Allow test skips or net assertion deletions only
#   LOOP_ALLOW_VENDOR_EDIT=1   Allow direct edits to generated/vendored paths only
#   LOOP_SKIP_REVIEW=1         Bypass commit review-marker gate only (prints loud warning)
#   LOOP_ALLOW_SECRET_FP=1     Last-resort override for verified false-positive secret ONLY
#   LOOP_SKIP_GRADLE=1         Skip Gradle compile/test steps when debugging non-JVM files
#   LOOP_FULL_BUILD=1          Also run `./gradlew buildPlugin` in full mode
#   LOOP_STRICT_SKILLS=1       Treat check_agent_skills.sh as blocking in fast/commit/full mode
#   LOOP_VERBOSE=1             Disable output compaction
set -euo pipefail

mode="${1:-fast}"

if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  echo "[loop] WARN: not inside a git repository; skipping." >&2
  exit 0
fi

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
git_dir="$(git rev-parse --absolute-git-dir 2>/dev/null || git rev-parse --git-dir)"

compact_sh="$repo_root/scripts/loop/compact.sh"
anti_gaming_sh="$repo_root/scripts/loop/anti_gaming.sh"
marker_dir="${git_dir}/loop"
marker_file="${marker_dir}/reviewed_diff_hash"

REVIEW_LINE_THRESHOLD="${LOOP_REVIEW_LINES:-80}"
REVIEW_FILE_THRESHOLD="${LOOP_REVIEW_FILES:-3}"

if [[ "${LOOP_SKIP:-0}" == "1" ]]; then
  echo "[loop] WARN: verification skipped via LOOP_SKIP=1 (CI will still enforce)." >&2
  exit 0
fi

head_exists() {
  git rev-parse --verify --quiet "HEAD^{commit}" >/dev/null 2>&1
}

# List changed files based on mode (cached for commit when staged files exist).
list_changed_files() {
  local target_mode="$1"
  local out=""
  if [[ "$target_mode" == "commit" ]]; then
    out="$(git diff --cached --name-only --diff-filter=ACMRD 2>/dev/null || true)"
    if [[ -n "$out" ]]; then
      printf '%s\n' "$out" | sed 's/\r$//' | sort -u
      return
    fi
  fi
  {
    if head_exists; then
      git diff --name-only --diff-filter=ACMRD HEAD 2>/dev/null || true
    else
      git diff --cached --name-only --diff-filter=ACMRD 2>/dev/null || true
    fi
    git ls-files --others --exclude-standard 2>/dev/null || true
  } | sed 's/\r$//' | sed '/^$/d' | sort -u
}

# Deterministic hash of the diff to be reviewed (staged if non-empty, else working tree + untracked).
# Omits MODE prefix and excludes doc files (.md/.txt/.rst) consistently so modified diffs match before/after `git add`.
compute_diff_hash() {
  python3 - <<'PY'
import hashlib, os, subprocess

def git(*args):
    return subprocess.run(["git", *args], capture_output=True)

excl = ("--", ".", ":(exclude)*.md", ":(exclude)*.txt", ":(exclude)*.rst")
h = hashlib.sha256()
staged = git("diff", "--cached", "--name-only", "--diff-filter=ACMRD").stdout.decode("utf-8", "replace").strip()
if staged:
    h.update(git("diff", "--cached", "--diff-filter=ACMRD", *excl).stdout)
else:
    has_head = git("rev-parse", "--verify", "--quiet", "HEAD^{commit}").returncode == 0
    if has_head:
        h.update(git("diff", "--diff-filter=ACMRD", "HEAD", *excl).stdout)
    untracked = sorted(l for l in git("ls-files", "--others", "--exclude-standard").stdout.decode("utf-8", "replace").splitlines() if l.strip())
    for rel in untracked:
        if os.path.isfile(rel) and not rel.endswith((".md", ".txt", ".rst")):
            h.update(f"UNTRACKED:{rel}\n".encode("utf-8"))
            try:
                with open(rel, "rb") as f:
                    h.update(f.read())
            except OSError:
                pass
print(h.hexdigest())
PY
}

# Evaluates whether changed files hit the independent review threshold.
# Prints "<0|1>|<reason>"
check_review_needed() {
  local target_mode="$1"
  python3 - "$target_mode" "$REVIEW_LINE_THRESHOLD" "$REVIEW_FILE_THRESHOLD" <<'PY'
import os, re, subprocess, sys

target_mode = sys.argv[1]
line_thresh = int(sys.argv[2])
file_thresh = int(sys.argv[3])

def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, encoding="utf-8", errors="replace")

logic_exts = (".java", ".kt", ".kts", ".dart", ".js", ".ts", ".py", ".sh", ".yaml", ".yml", ".json", ".xml", ".flex", ".bnf", ".properties")
sensitive_re = re.compile(
    r"(^|/)(lsp|bridge)/|build\.gradle\.kts$|settings\.gradle\.kts$|gradle\.properties$|"
    r"^\.github/|^\.githooks/|^scripts/loop/|plugin\.xml$|"
    r"DartBridgeLspServer|DartAnalysisServerService"
)

def is_logic(p):
    if p.startswith("third_party/gen/") or p.startswith("third_party/tool/baseline/"):
        return False
    if p.endswith((".md", ".txt", ".rst")):
        return False
    return p.endswith(logic_exts) or p.startswith(".githooks/")

staged_files = [l.rstrip("\r") for l in git("diff", "--cached", "--name-only", "--diff-filter=ACMRD").stdout.splitlines() if l.strip()]
use_staged = (target_mode == "commit" and len(staged_files) > 0)

if use_staged:
    numstat = git("diff", "--cached", "--numstat", "--diff-filter=ACMRD").stdout
    files = staged_files
    untracked = []
else:
    has_head = git("rev-parse", "--verify", "--quiet", "HEAD^{commit}").returncode == 0
    numstat = git("diff", "--numstat", "--diff-filter=ACMRD", "HEAD").stdout if has_head else git("diff", "--cached", "--numstat", "--diff-filter=ACMRD").stdout
    files = [l.rstrip("\r") for l in git("diff", "--name-only", "--diff-filter=ACMRD", "HEAD").stdout.splitlines() if l.strip()] if has_head else staged_files
    untracked = [l.rstrip("\r") for l in git("ls-files", "--others", "--exclude-standard").stdout.splitlines() if l.strip()]

all_files = sorted(set(files + untracked))
logic_files = [p for p in all_files if is_logic(p)]
sensitive_hits = [p for p in logic_files if sensitive_re.search(p)]

total_lines = 0
for raw in numstat.splitlines():
    parts = raw.rstrip("\r").split("\t")
    if len(parts) < 3:
        continue
    added, deleted, path = parts[0], parts[1], parts[2]
    if not is_logic(path):
        continue
    if added.isdigit():
        total_lines += int(added)
    if deleted.isdigit():
        total_lines += int(deleted)

for rel in untracked:
    if is_logic(rel) and os.path.isfile(rel):
        try:
            with open(rel, "rb") as f:
                data = f.read()
            if b"\x00" not in data[:4096]:
                total_lines += len(data.splitlines())
        except OSError:
            pass

reasons = []
if sensitive_hits:
    reasons.append(f"sensitive path(s): {', '.join(sensitive_hits[:3])}")
if total_lines >= line_thresh:
    reasons.append(f"{total_lines} logic lines changed (>= {line_thresh})")
if len(logic_files) >= file_thresh:
    reasons.append(f"{len(logic_files)} logic files changed (>= {file_thresh})")

if reasons:
    print("1|" + "; ".join(reasons))
else:
    print("0|")
PY
}

is_relevant_file() {
  local p="$1"
  case "$p" in
    *.java|*.kt|*.kts|*.dart|*.js|*.mjs|*.cjs|*.ts|*.py|*.sh|*.bash|*.json|*.yaml|*.yml|*.xml|*.flex|*.bnf|*.properties|*.toml) return 0 ;;
    .githooks/*|.github/*|.aiexclude|.agents/skills/*|.agents/rules/*) return 0 ;;
    README.md) return 0 ;;
    third_party/src/main/resources/icons/*) return 0 ;;
    *) return 1 ;;
  esac
}

# Shared YAML/JSON validator invoked via python3 inside compact.sh.
check_config_syntax() {
  local cfg_files=("$@")
  bash "$compact_sh" "config syntax" -- python3 -c '
import json, os, sys
errors = []
try:
    import yaml
    has_yaml = True
except ImportError:
    has_yaml = False
for p in sys.argv[1:]:
    if not os.path.isfile(p):
        continue
    try:
        if p.endswith(".json"):
            with open(p, "r", encoding="utf-8") as f:
                json.load(f)
        elif p.endswith((".yaml", ".yml")):
            if has_yaml:
                with open(p, "r", encoding="utf-8") as f:
                    yaml.safe_load(f)
            else:
                with open(p, "r", encoding="utf-8") as f:
                    lines = f.read().splitlines()
                for idx, line in enumerate(lines, start=1):
                    if line.startswith("\t"):
                        errors.append(f"{p}:{idx}: leading tab indentation in YAML")
    except Exception as e:
        errors.append(f"{p}: {e}")
if errors:
    for err in errors:
        print(err, file=sys.stderr)
    sys.exit(1)
' "${cfg_files[@]}"
}

run_codegen_notice() {
  local changed=("$@")
  local drift=()
  for p in "${changed[@]}"; do
    case "$p" in
      third_party/src/main/java/com/jetbrains/lang/dart/Dart.bnf)
        drift+=("Dart.bnf changed — regenerate parser/PSI via GrammarKit (see third_party/gen/ABOUT.md)")
        ;;
      third_party/src/main/java/com/jetbrains/lang/dart/lexer/Dart.flex|third_party/src/main/java/com/jetbrains/lang/dart/lexer/DartDoc.flex)
        drift+=("$p changed — regenerate lexer via JFlex (see third_party/gen/ABOUT.md)")
        ;;
      third_party/src/main/resources/icons/*)
        drift+=("$p changed — regenerate DartIcons via 'Generate icon classes' IDE run config (read-only notice)")
        ;;
    esac
  done
  for msg in "${drift[@]+"${drift[@]}"}"; do
    [[ -n "$msg" ]] && echo "[loop] NOTICE (read-only codegen): ${msg}"
  done
}

run_diff_checks() {
  local target_mode="$1"
  local files=()
  while IFS= read -r line; do
    [[ -n "$line" ]] && files+=("$line")
  done < <(list_changed_files "$target_mode")

  if [[ ${#files[@]} -eq 0 ]]; then
    return 0
  fi

  local relevant=()
  local sh_files=()
  local cfg_files=()
  local js_files=()
  local jvm_changed=0
  local ai_cfg_changed=0
  local skills_changed=0
  local reviewer_tests_changed=0

  for p in "${files[@]}"; do
    if is_relevant_file "$p"; then
      relevant+=("$p")
    fi
    case "$p" in
      *.sh|.githooks/*) [[ -f "$p" ]] && sh_files+=("$p") ;;
    esac
    case "$p" in
      *.json|*.yaml|*.yml) [[ -f "$p" ]] && cfg_files+=("$p") ;;
    esac
    case "$p" in
      *.js|*.mjs|*.cjs) [[ -f "$p" ]] && js_files+=("$p") ;;
    esac
    case "$p" in
      *.java|*.kt|*.kts|third_party/gradle.properties|third_party/gradle/libs.versions.toml) jvm_changed=1 ;;
    esac
    case "$p" in
      .aiexclude|.gemini/config.yaml|.agents/rules/*) ai_cfg_changed=1 ;;
    esac
    case "$p" in
      .agents/skills/*|README.md) skills_changed=1 ;;
    esac
    case "$p" in
      .github/scripts/*|.github/assign-reviewers.yml) reviewer_tests_changed=1 ;;
    esac
  done

  if [[ ${#relevant[@]} -eq 0 ]]; then
    return 0
  fi

  local failed=0

  # 1. Anti-gaming / styleguide / vendor-path / secret scan (blocking in Strict)
  if ! bash "$compact_sh" "anti_gaming (${target_mode})" -- bash "$anti_gaming_sh" --mode "$target_mode"; then
    failed=1
  fi

  # 2. Shell script syntax (+ shellcheck if installed)
  if [[ ${#sh_files[@]} -gt 0 ]]; then
    if ! bash "$compact_sh" "bash -n" -- bash -n "${sh_files[@]}"; then
      failed=1
    fi
    if command -v shellcheck >/dev/null 2>&1; then
      if ! bash "$compact_sh" "shellcheck" -- shellcheck -S warning "${sh_files[@]}"; then
        failed=1
      fi
    fi
  fi

  # 3. JSON / YAML syntax
  if [[ ${#cfg_files[@]} -gt 0 ]]; then
    if ! check_config_syntax "${cfg_files[@]}"; then
      failed=1
    fi
  fi

  # 4. Node.js syntax & reviewer script tests
  if [[ ${#js_files[@]} -gt 0 ]] && command -v node >/dev/null 2>&1; then
    for jf in "${js_files[@]}"; do
      if ! bash "$compact_sh" "node --check ${jf}" -- node --check "$jf"; then
        failed=1
      fi
    done
  fi
  if [[ $reviewer_tests_changed -eq 1 ]] && command -v node >/dev/null 2>&1; then
    if ! bash "$compact_sh" "assign-reviewers tests" -- node --test .github/scripts/*.test.js; then
      failed=1
    fi
  fi

  # 5. Existing repo AI config check
  if [[ $ai_cfg_changed -eq 1 ]] && [[ -x tool/check_ai_config.sh ]]; then
    if ! bash "$compact_sh" "check_ai_config" -- bash tool/check_ai_config.sh; then
      failed=1
    fi
  fi

  # 6. Existing repo agent skills check (warn unless LOOP_STRICT_SKILLS=1 due to custom-fork sync-custom-fork)
  if [[ $skills_changed -eq 1 ]]; then
    if [[ -x tool/check_agent_skills.sh ]]; then
      if ! bash "$compact_sh" "check_agent_skills" -- bash tool/check_agent_skills.sh; then
        if [[ "${LOOP_STRICT_SKILLS:-0}" == "1" ]]; then
          failed=1
        else
          echo "[loop] WARN: check_agent_skills failed (known custom-fork drift; set LOOP_STRICT_SKILLS=1 to block)." >&2
        fi
      fi
    fi
    if [[ -x tool/validate_skills.sh ]] && command -v dart >/dev/null 2>&1; then
      if ! bash "$compact_sh" "validate_skills" -- bash tool/validate_skills.sh; then
        failed=1
      fi
    fi
  fi

  # 7. Gradle incremental compile when JVM files changed (can skip via LOOP_SKIP_GRADLE=1)
  if [[ $jvm_changed -eq 1 ]] && [[ "${LOOP_SKIP_GRADLE:-0}" != "1" ]] && [[ -x ./gradlew ]]; then
    if ! bash "$compact_sh" "gradlew compile" -- ./gradlew compileJava compileKotlin compileTestJava compileTestKotlin --console=plain -q; then
      failed=1
    fi
  fi

  # 8. Read-only codegen drift notice
  run_codegen_notice "${files[@]}"

  # 9. Review threshold reminder / Strict marker gate
  local review_info
  review_info="$(check_review_needed "$target_mode")"
  local need_review="${review_info%%|*}"
  local review_reason="${review_info#*|}"
  if [[ "$need_review" == "1" ]]; then
    if [[ "$target_mode" == "commit" ]]; then
      local cur_hash recorded_hash=""
      cur_hash="$(compute_diff_hash)"
      if [[ -f "$marker_file" ]]; then
        recorded_hash="$(tr -d '[:space:]' <"$marker_file")"
      fi
      if [[ "$cur_hash" != "$recorded_hash" ]]; then
        if [[ "${LOOP_SKIP_REVIEW:-0}" == "1" ]]; then
          echo "[loop] WARN (LOOP_SKIP_REVIEW=1): bypassed review marker gate (${review_reason})." >&2
        else
          echo "[loop] FAIL: independent review required before commit (${review_reason})." >&2
          echo "[loop] Run a fresh-context read-only review using scripts/loop/review-prompt.md (max 2 rounds), then run:" >&2
          echo "[loop]   bash scripts/loop/verify.sh mark-reviewed" >&2
          failed=1
        fi
      fi
    else
      echo "[loop] REVIEW REMINDER: ${review_reason} — run fresh-context review using scripts/loop/review-prompt.md before commit."
    fi
  fi

  return "$failed"
}

run_full_checks() {
  local failed=0

  if ! bash "$compact_sh" "anti_gaming (full)" -- bash "$anti_gaming_sh" --mode full; then
    failed=1
  fi

  local all_sh=()
  local loop_sh=()
  while IFS= read -r f; do
    [[ -n "$f" && -f "$f" ]] && all_sh+=("$f")
  done < <(find tool third_party/tool scripts/loop .githooks -type f \( -name '*.sh' -o -path '.githooks/*' \) 2>/dev/null | sort)
  while IFS= read -r f; do
    [[ -n "$f" && -f "$f" ]] && loop_sh+=("$f")
  done < <(find scripts/loop .githooks -type f \( -name '*.sh' -o -path '.githooks/*' \) 2>/dev/null | sort)
  if [[ ${#all_sh[@]} -gt 0 ]]; then
    if ! bash "$compact_sh" "bash -n (all scripts)" -- bash -n "${all_sh[@]}"; then
      failed=1
    fi
  fi
  # Scope shellcheck to Loop-owned scripts to avoid blocking on pre-existing upstream warnings
  # (e.g. SC2034 in third_party/tool/kokoro/deploy.sh).
  if [[ ${#loop_sh[@]} -gt 0 ]] && command -v shellcheck >/dev/null 2>&1; then
    if ! bash "$compact_sh" "shellcheck (loop scripts)" -- shellcheck -S warning "${loop_sh[@]}"; then
      failed=1
    fi
  fi

  local cfg_full=()
  for f in .agents/hooks.json .claude/settings.json .gemini/config.yaml .github/workflows/*.yml .github/workflows/*.yaml; do
    [[ -f "$f" ]] && cfg_full+=("$f")
  done
  if [[ ${#cfg_full[@]} -gt 0 ]]; then
    if ! check_config_syntax "${cfg_full[@]}"; then
      failed=1
    fi
  fi

  if [[ -x tool/check_ai_config.sh ]]; then
    if ! bash "$compact_sh" "check_ai_config" -- bash tool/check_ai_config.sh; then
      failed=1
    fi
  fi

  if [[ -x tool/check_agent_skills.sh ]]; then
    if ! bash "$compact_sh" "check_agent_skills" -- bash tool/check_agent_skills.sh; then
      if [[ "${LOOP_STRICT_SKILLS:-0}" == "1" ]]; then
        failed=1
      else
        echo "[loop] WARN: check_agent_skills failed (known custom-fork drift; set LOOP_STRICT_SKILLS=1 to block)." >&2
      fi
    fi
  fi

  if command -v node >/dev/null 2>&1 && compgen -G ".github/scripts/*.test.js" >/dev/null; then
    if ! bash "$compact_sh" "assign-reviewers tests" -- node --test .github/scripts/*.test.js; then
      failed=1
    fi
  fi

  if [[ "${LOOP_SKIP_GRADLE:-0}" != "1" ]] && [[ -x ./gradlew ]]; then
    if ! bash "$compact_sh" "gradlew unit tests" -- ./gradlew :test --tests "com.jetbrains.lang.dart.*" --console=plain -q; then
      failed=1
    fi
    if [[ "${LOOP_FULL_BUILD:-0}" == "1" || "${CI:-false}" == "true" ]]; then
      if ! bash "$compact_sh" "gradlew buildPlugin" -- ./gradlew buildPlugin --console=plain -q; then
        failed=1
      fi
    fi
  fi

  return "$failed"
}

show_status() {
  echo "Loop Engineering Status (Tier: Strict)"
  echo "  repo_root: $repo_root"
  echo "  core.hooksPath: $(git config --get core.hooksPath 2>/dev/null || echo '<unset>')"
  echo "  review thresholds: lines>=${REVIEW_LINE_THRESHOLD}, files>=${REVIEW_FILE_THRESHOLD}"
  echo "  review marker: $([[ -f "$marker_file" ]] && head -c 12 "$marker_file" || echo '<none>')"
  echo "  tools:"
  for t in git bash python3 jq node dart java gradlew shellcheck gitleaks; do
    if [[ "$t" == "gradlew" ]]; then
      [[ -x ./gradlew ]] && echo "    + ./gradlew" || echo "    - ./gradlew"
    elif command -v "$t" >/dev/null 2>&1; then
      echo "    + $t"
    else
      echo "    - $t (optional/missing)"
    fi
  done
  echo "  DART_HOME: ${DART_HOME:-<unset>}"
}

case "$mode" in
  fast)
    run_diff_checks fast
    ;;
  commit)
    run_diff_checks commit
    ;;
  full)
    run_full_checks
    ;;
  mark-reviewed)
    mkdir -p "$marker_dir"
    hash="$(compute_diff_hash)"
    printf '%s\n' "$hash" >"$marker_file"
    echo "[loop] Recorded review marker (${hash:0:12}) in ${marker_file}."
    ;;
  status)
    show_status
    ;;
  *)
    echo "Usage: verify.sh [fast|commit|full|mark-reviewed|status]" >&2
    exit 2
    ;;
esac
