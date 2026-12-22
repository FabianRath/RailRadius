#!/bin/bash
# variants.sh <out file> [batch 1|2|3]: times each prototype variant on the 20 bench starts (best of 3) and checks its results on
# 20 bench + 200 random starts against the server's (oracle-*.txt.gz). Run from backend/data/radical.
OUT=$1; : > $OUT
C=/e/Railradius/docs/research/search-2026-12/harness/compare.py
run() { # name env... -- args after maxT
  local name=$1; shift
  echo "=== $name" >> $OUT
  env "$@" ./target/release/proto.exe flat bench20.txt v-bench.txt 3 5 $ARGS 2>/dev/null >> $OUT
  env "$@" ./target/release/proto.exe flat rand200.txt v-rand.txt 1 5 $ARGS 2>/dev/null | sed 's/^/rand200 /' >> $OUT
  python $C oracle-bench20.txt.gz v-bench.txt | sed 's/^/bench20 /' >> $OUT
  python $C oracle-rand200.txt.gz v-rand.txt | sed 's/^/rand200 /' >> $OUT
}
case "${2:-1}" in
  1)
    ARGS=""; run base X=1
    ARGS="-24 48 4"; run rare-lt4 X=1
    ARGS="-24 48 8"; run rare-lt8 X=1
    ARGS="5 10"; run window-05-10 X=1
    ARGS="6 22"; run window-06-22 X=1
    ARGS=""; run weekdays PROTO_WEEKDAYS=1
    ARGS=""; run tol2 PROTO_TOL_MIN=2
    ARGS=""; run tol5 PROTO_TOL_MIN=5
    ARGS=""; run tol10 PROTO_TOL_MIN=10 ;;
  2)
    ARGS=""; run reorder PROTO_REORDER=1
    ARGS=""; run nodays PROTO_NODAYS=1
    ARGS=""; run static PROTO_STATIC=1
    ARGS=""; run weekdays+reorder PROTO_WEEKDAYS=1 PROTO_REORDER=1 ;;
  3)
    ARGS=""; run periods1 PROTO_PERIODS=1
    ARGS=""; run periods2 PROTO_PERIODS=2
    ARGS=""; run periods3 PROTO_PERIODS=3 ;;
esac
