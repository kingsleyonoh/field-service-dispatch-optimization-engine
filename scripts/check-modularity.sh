#!/usr/bin/env bash
set -euo pipefail

scan_dir="${1:-src/main/scala}"
file_threshold="${2:-250}"
function_threshold="${3:-40}"
type_threshold="${4:-180}"

if [[ ! -d "$scan_dir" ]]; then
  echo "check-modularity: directory not found: $scan_dir" >&2
  exit 2
fi

violations=""
while IFS= read -r -d '' file; do
  lines="$(wc -l < "$file" | tr -d '[:space:]')"
  if (( lines > file_threshold )); then
    violations+="$(printf 'FILE_SIZE %5d %s' "$lines" "$file")"$'\n'
  fi

  scan_output="$(awk -v function_threshold="$function_threshold" -v type_threshold="$type_threshold" '
    function brace_delta(text,    opens, closes, copy) {
      copy = text
      opens = gsub(/\{/, "", copy)
      copy = text
      closes = gsub(/\}/, "", copy)
      return opens - closes
    }

    function trim(text) {
      sub(/^[[:space:]]+/, "", text)
      sub(/[[:space:]]+$/, "", text)
      return text
    }

    function flush_def(end_line,    span) {
      if (def_name != "") {
        span = end_line - def_start + 1
        if (span > function_threshold) {
          printf "FUNCTION %5d %s:%d %s\n", span, FILENAME, def_start, def_name
        }
      }
      def_name = ""
      def_start = 0
    }

    function flush_type(end_line,    span) {
      if (type_name != "" && type_seen_open) {
        span = end_line - type_start + 1
        if (span > type_threshold) {
          printf "TYPE     %5d %s:%d %s\n", span, FILENAME, type_start, type_name
        }
      }
      type_name = ""
      type_start = 0
      type_depth = 0
      type_seen_open = 0
    }

    /^[[:space:]]*((private|protected)(\[[^]]+\])?[[:space:]]+)?(override[[:space:]]+)?(inline[[:space:]]+)?def[[:space:]]+[A-Za-z_][A-Za-z0-9_]*/ {
      flush_def(FNR - 1)
      def_start = FNR
      def_name = trim($0)
    }

    /^[[:space:]]*((final|sealed|abstract)[[:space:]]+)*((case|private|protected)([[:space:]]+|\[[^]]+\][[:space:]]+))*((class|object|trait)[[:space:]]+[A-Za-z_][A-Za-z0-9_]*)/ {
      if (type_name == "" || !type_seen_open) {
        type_start = FNR
        type_name = trim($0)
        type_depth = brace_delta($0)
        type_seen_open = index($0, "{") > 0
        if (type_seen_open && type_depth <= 0) {
          flush_type(FNR)
        }
      }
      next
    }

    {
      if (type_name != "") {
        delta = brace_delta($0)
        if (!type_seen_open && index($0, "{") > 0) type_seen_open = 1
        type_depth += delta
        if (type_seen_open && type_depth <= 0) {
          flush_type(FNR)
        }
      }
    }

    END {
      flush_def(FNR)
      if (type_name != "") flush_type(FNR)
    }
  ' "$file")"
  if [[ -n "$scan_output" ]]; then
    violations+="$scan_output"$'\n'
  fi
done < <(find "$scan_dir" -type f -name '*.scala' -print0)

if [[ -n "$violations" ]]; then
  printf '%s' "$violations"
  exit 1
fi
