#!/usr/bin/env bash
# Compiles and runs the isolated searchText / incremental-likes experiments.
# Production code is never built or modified.
#
# Requirements: kotlinc + java (Termux: pkg install kotlin).
# The SQL timings live in sqlite/searchtext_proto.py and need only python3.
set -euo pipefail

EXP="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$EXP/../.." && pwd)"
OUT="$EXP/build"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$PREFIX/opt/kotlin/lib/kotlin-stdlib.jar}"

[[ -f "$KOTLIN_STDLIB" ]] || {
    echo "Missing $KOTLIN_STDLIB; set KOTLIN_STDLIB to the Kotlin stdlib jar." >&2
    exit 1
}

if [[ "${1:-}" != "run-only" ]]; then
    rm -rf "$OUT"
    mkdir -p "$OUT/classes" "$OUT/sources/com/metrolist/shared/utils"
    # Plain kotlinc rejects expect/actual in a single module. The harness copies the
    # real sources and only rewrites the platform declarations: the search logic
    # itself is compiled untouched.
    sed '/internal expect fun decomposeCanonical/d; /internal expect fun composeCanonical/d' \
        "$ROOT/shared/src/commonMain/kotlin/com/metrolist/shared/utils/SearchNormalization.kt" \
        > "$OUT/sources/com/metrolist/shared/utils/SearchNormalization.kt"
    sed 's/internal actual fun/internal fun/' \
        "$ROOT/shared/src/jvmSharedMain/kotlin/com/metrolist/shared/utils/SearchNormalization.jvm.kt" \
        > "$OUT/sources/com/metrolist/shared/utils/SearchNormalization.jvm.kt"
    kotlinc \
        "$OUT/sources/com/metrolist/shared/utils/SearchNormalization.kt" \
        "$OUT/sources/com/metrolist/shared/utils/SearchNormalization.jvm.kt" \
        "$EXP/harness/AtomicfuLock.kt" \
        "$EXP/src/SearchTextPrototype.kt" \
        "$EXP/src/LikesIncremental.kt" \
        -d "$OUT/classes"
else
    shift
fi

CP="$OUT/classes:$KOTLIN_STDLIB"

case "${1:-all}" in
    searchtext) java -cp "$CP" experimental.searchtext.SearchTextPrototypeKt ;;
    likes) java -cp "$CP" experimental.searchtext.LikesIncrementalKt ;;
    all)
        java -cp "$CP" experimental.searchtext.SearchTextPrototypeKt
        java -cp "$CP" experimental.searchtext.LikesIncrementalKt
        ;;
    *)
        echo "usage: $0 [searchtext|likes|all]" >&2
        exit 2
        ;;
esac
