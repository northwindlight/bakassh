#!/usr/bin/env bash
set -euo pipefail
root_dir=$(cd -- "$(dirname -- "$0")/../.." && pwd)
test_dir=$(mktemp -d)
trap 'rm -rf -- "$test_dir"' EXIT
jdk_dir=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
cpp_dir="$root_dir/app/src/main/cpp"
gcc -std=c11 -shared -fPIC -O2 -Wall -Wno-maybe-uninitialized \
    -I"$jdk_dir/include" -I"$jdk_dir/include/linux" -I"$root_dir/tests/host" \
    -I"$cpp_dir/libvterm/include" -I"$cpp_dir/libvterm/src" \
    "$cpp_dir/libvterm_jni.c" "$cpp_dir"/libvterm/src/*.c -o "$test_dir/libbakasshterm.so"
"$jdk_dir/bin/javac" -d "$test_dir" \
    "$root_dir/app/src/main/java/dev/northwind/bakassh/NativeTerm.java" \
    "$root_dir/benchmarks/shared/dev/northwind/bakassh/TerminalWorkload.java" \
    "$root_dir/tests/host/ContentionBenchmark.java" \
    "$root_dir/tests/host/ReplayRegression.java"
if [[ ${1:-} == --frame-budget ]]; then
    "$jdk_dir/bin/javac" -cp "$test_dir" -d "$test_dir" "$root_dir/tests/host/FrameBudgetBenchmark.java"
    "$jdk_dir/bin/java" -Djava.library.path="$test_dir" -cp "$test_dir" dev.northwind.bakassh.FrameBudgetBenchmark
    exit
fi
if [[ ${1:-} == --contention ]]; then
    "$jdk_dir/bin/java" -Djava.library.path="$test_dir" -cp "$test_dir" dev.northwind.bakassh.ContentionBenchmark
    exit
fi
"$jdk_dir/bin/java" -Djava.library.path="$test_dir" -cp "$test_dir" dev.northwind.bakassh.ReplayRegression "${1:-12}"
