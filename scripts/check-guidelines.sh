#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

colour_literals() {
  local file
  while IFS= read -r -d '' file; do
    [[ "$file" == frontend/css/tokens.css ]] && continue
    if hits=$(awk -v file="$file" '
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
        print file ":" NR ":" code
      }
    ' "$file" \
      | grep -E "(^|[:(, '\"\`])#[0-9a-fA-F]{3,8}\b|(rgba?|hsla?)\(\s*[0-9.]" \
      | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(//|<!--)'); then
      printf '%s\n' "$hits"
    fi
  done < <(find frontend/css frontend/js -type f \( -name '*.css' -o -name '*.js' \) -print0)
}

colour_hits=$(colour_literals)
if [[ -n "$colour_hits" ]]; then
  printf '%s\n' "$colour_hits"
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

if output=$(backend/mvnw -B -q -f backend/pom.xml \
  -Dtest=GtfsDataServiceTest#feedFilesStartingWithAByteOrderMarkAreParsed test 2>&1); then
  :
else
  printf '%s\n' "$output" >&2
  exit 1
fi
