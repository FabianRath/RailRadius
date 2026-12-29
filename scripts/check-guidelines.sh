#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# Lines of the CSS and JS files with their comment blocks blanked out, then the colour literals among them. Read into a
# variable first, so that a failing find or awk ends the script instead of looking like no hits
code_lines=$(find frontend/css frontend/js -type f \( -name '*.css' -o -name '*.js' \) ! -path frontend/css/tokens.css \
  -exec awk '
  FNR == 1 { inside_comment = 0 }
  {
    remainder = $0
    code = ""
    while (length(remainder) > 0) {
      if (inside_comment) {
        end = index(remainder, "*/")
        if (end == 0) {
          remainder = ""
          break
        }
        remainder = substr(remainder, end + 2)
        inside_comment = 0
        code = code " "
      } else {
        start = index(remainder, "/*")
        if (start == 0) {
          code = code remainder
          remainder = ""
          break
        }
        code = code substr(remainder, 1, start - 1) " "
        remainder = substr(remainder, start + 2)
        inside_comment = 1
      }
    }
    print FILENAME ":" FNR ":" code
  }
' {} +)
if grep -aE "(^|[:(, '\"\`])#[0-9a-fA-F]{3,8}\b|(rgba?|hsla?)\(\s*[0-9.]" <<< "$code_lines" \
  | grep -avE '^[^:]+:[0-9]+:[[:space:]]*(//|<!--)'; then
  echo "Guideline check failed: frontend colours must use design tokens." >&2
  exit 1
fi

if grep -RIn '/api/' frontend/js --include='*.js' \
  | grep -v 'frontend/js/api.js:' \
  | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(//|/\*|\*|<!--)'; then
  echo "Guideline check failed: frontend backend endpoints must be called through js/api.js." >&2
  exit 1
fi

if bom_files=$(grep -rIl $'\xEF\xBB\xBF' frontend \
  --include='*.css' --include='*.html' --include='*.js' --include='*.mjs'); then
  printf 'Guideline check failed: frontend source files must not contain a UTF-8 BOM:\n%s\n' "$bom_files" >&2
  exit 1
fi

# Windows starts a script without the executable permission and git does not report it there, Linux refuses. Read from
# git's index, so a new file counts once it is staged. A script without #! is sourced, never started
started=$(git grep --cached -nI '^#!' | sed -n 's/:1:#!.*//p')
not_executable=$(git ls-files -s | sed -n 's/^100644 [^\t]*\t//p')
if refused=$(grep -Fxf <(printf '%s\n' "$started") <<< "$not_executable"); then
  printf 'Guideline check failed: Linux cannot start these scripts, run git update-index --chmod=+x on them:\n%s\n' \
    "$refused" >&2
  exit 1
fi
