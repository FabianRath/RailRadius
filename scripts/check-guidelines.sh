#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

if grep -rnE "(^|[:(, '\"\`])#[0-9a-fA-F]{3,8}\b|(rgba?|hsla?)\(\s*[0-9.]" \
  frontend/css frontend/js --include='*.css' --include='*.js' \
  | grep -v 'frontend/css/tokens.css' \
  | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(//|/\*|\*|<!--)'; then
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
