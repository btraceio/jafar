#!/usr/bin/env bash
# Builds the static library, links it the ways a native agent does, guards its size and its
# external symbols, then writes every output shape with examples/demo.c and reads it back with
# Jafar's Go parser (check/). Run from anywhere; needs cargo, a C compiler and Go.
set -euo pipefail
cd "$(dirname "$0")/.."
CC=${CC:-cc}
T=target/check
rm -rf "$T" && mkdir -p "$T/out"

cargo build --release --quiet
LIB=target/release/libvirel_writer.a

# 1. An executable, with and without --gc-sections (the latter needs the personality stub).
$CC -std=c11 -Wall -Wextra -Werror -O2 -Iinclude examples/demo.c "$LIB" -Wl,--gc-sections -o "$T/demo"
$CC -std=c11 -O2 -Iinclude examples/demo.c "$LIB" -o "$T/demo-nogc"
$CC -std=c11 -Wall -Wextra -Werror -O2 -Iinclude examples/bench.c "$LIB" -Wl,--gc-sections -o "$T/bench" # built, not run
$CC -std=c11 -Wall -Wextra -Werror -O2 -Iinclude examples/abi_test.c "$LIB" -Wl,--gc-sections -o "$T/abi_test"

# 2. A shared library exporting the whole C ABI, linked as a JVMTI agent would be: only the
#    agent's own symbols exported (--exclude-libs), unused code collected (--gc-sections).
syms=$(sed -n 's/^\(int\|void\|size_t\) \(virel_[a-z_]*\)(.*/\2/p' include/virel_writer.h)
{ echo "{ global:"; for s in $syms; do echo "  $s;"; done; echo "local: *; };"; } > "$T/exports.map"
printf 'int virel_writer_marker;\n' > "$T/empty.c"
$CC -O2 -fPIC -shared "$T/empty.c" -Wl,--whole-archive "$LIB" -Wl,--no-whole-archive \
  -Wl,--gc-sections -Wl,--version-script="$T/exports.map" -o "$T/libvirel_writer.so"
for s in $syms; do
  nm -D --defined-only "$T/libvirel_writer.so" | grep -qw "$s" || { echo "missing export $s"; exit 1; }
done
text=$(size -A "$T/libvirel_writer.so" | awk '$1 == ".text" { print $2 }')
budget=$((36 * 1024))
echo "whole C ABI in a shared library: .text = $text bytes (budget $budget)"
[ "$text" -le "$budget" ] || { echo "the library grew past its size budget"; exit 1; }
allowed='^(abort|bcmp|memcmp|memcpy|memmove|memset|strlen|write|writev|fcntl|pwrite|pwrite64|lseek|lseek64|__errno_location|__error|__cxa_finalize|__gmon_start__|_ITM_deregisterTMCloneTable|_ITM_registerTMCloneTable)$'
extra=$(nm -D --undefined-only "$T/libvirel_writer.so" | awk '{ print $NF }' | sed 's/@.*//' | grep -Ev "$allowed" || true)
[ -z "$extra" ] || { echo "unexpected external symbols:"; echo "$extra"; exit 1; }

# 3. The C ABI's argument and state contract.
"$T/abi_test" "$T/out"

# 4. Write every shape and read it back.
"$T/demo" "$T/out"
"$T/demo-nogc" "$T/out" > /dev/null
(cd check && go run . "../$T/out")
