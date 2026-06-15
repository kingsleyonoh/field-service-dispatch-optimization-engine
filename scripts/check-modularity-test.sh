#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
script="$repo_root/scripts/check-modularity.sh"
workspace="$(mktemp -d)"
trap 'rm -rf "$workspace"' EXIT

mkdir -p "$workspace/src"

# Two individually-safe files whose aggregate wc total exceeds the threshold.
# The scanner must not treat wc's trailing "total" row as a file violation.
for file in A.scala B.scala; do
  for i in $(seq 1 200); do
    printf 'object Line%s%d\n' "${file%.scala}" "$i"
  done > "$workspace/src/$file"
done

safe_output="$("$script" "$workspace/src" 250)"
if [[ -n "$safe_output" ]]; then
  echo "Expected safe files to produce no modularity violations, got:" >&2
  echo "$safe_output" >&2
  exit 1
fi

# One genuinely oversized file must still be reported.
for i in $(seq 1 251); do
  printf 'object Oversized%d\n' "$i"
done > "$workspace/src/Oversized.scala"

set +e
violation_output="$("$script" "$workspace/src" 250)"
violation_status=$?
set -e
if [[ "$violation_status" -ne 1 ]]; then
  echo "Expected oversized file scan to exit 1, got $violation_status" >&2
  echo "$violation_output" >&2
  exit 1
fi
if ! grep -q 'Oversized.scala' <<<"$violation_output"; then
  echo "Expected oversized file to be reported, got:" >&2
  echo "$violation_output" >&2
  exit 1
fi
if grep -q 'total' <<<"$violation_output"; then
  echo "Modularity scanner leaked wc total row:" >&2
  echo "$violation_output" >&2
  exit 1
fi

cat > "$workspace/src/LongFunction.scala" <<'SCALA'
object LongFunction {
  def oversized(): Unit = {
SCALA
for i in $(seq 1 41); do
  printf '    println("line %d")\n' "$i"
done >> "$workspace/src/LongFunction.scala"
cat >> "$workspace/src/LongFunction.scala" <<'SCALA'
  }
}
SCALA

set +e
function_output="$("$script" "$workspace/src" 250)"
function_status=$?
set -e
if [[ "$function_status" -ne 1 ]]; then
  echo "Expected long function scan to exit 1, got $function_status" >&2
  echo "$function_output" >&2
  exit 1
fi
if ! grep -q 'FUNCTION.*LongFunction.scala' <<<"$function_output"; then
  echo "Expected long function to be reported, got:" >&2
  echo "$function_output" >&2
  exit 1
fi

rm "$workspace/src/Oversized.scala" "$workspace/src/LongFunction.scala"
cat > "$workspace/src/LargeObject.scala" <<'SCALA'
object LargeObject {
SCALA
for i in $(seq 1 181); do
  printf '  val value%d = %d\n' "$i" "$i"
done >> "$workspace/src/LargeObject.scala"
cat >> "$workspace/src/LargeObject.scala" <<'SCALA'
}
SCALA

set +e
type_output="$("$script" "$workspace/src" 250)"
type_status=$?
set -e
if [[ "$type_status" -ne 1 ]]; then
  echo "Expected large object scan to exit 1, got $type_status" >&2
  echo "$type_output" >&2
  exit 1
fi
if ! grep -q 'TYPE.*LargeObject.scala' <<<"$type_output"; then
  echo "Expected large object to be reported, got:" >&2
  echo "$type_output" >&2
  exit 1
fi

echo "check-modularity-test: passed"
