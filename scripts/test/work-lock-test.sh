#!/usr/bin/env bash
# Checks scripts/lib/work-lock.sh: runs at the same moment go one after the other, a lock whose holder was killed is
# taken over, what a run starts passes, and every map script waits for the lock of the work folder. For the server's
# scripts, which don't wait: of runs at the same moment exactly one gets the lock.
# Usage: scripts/test/work-lock-test.sh
source "$(dirname "$0")/lib.sh"

cat > "$dir/count.sh" <<'RUN'
set -euo pipefail
source scripts/lib/work-lock.sh
hold_lock "$1/work/.lock"
n=$(cat "$1/count" 2> /dev/null || echo 0)
sleep 0.05
echo $((n + 1)) > "$1/count"
RUN
# Three that find no lock at the same moment, again and again: only one at a time may be inside
cat > "$dir/alone.sh" <<'RUN'
source scripts/lib/work-lock.sh
hold_lock "$1/fresh.lock"
[[ ! -e "$1/busy" ]] || echo overlap >> "$1/overlaps"
echo > "$1/busy"
sleep 0.02
rm "$1/busy"
RUN
for _ in {1..12}; do
  for _ in 1 2 3; do bash "$dir/alone.sh" "$dir" & done
  wait
done
[[ ! -e "$dir/overlaps" ]] || fail "two runs held the lock at once, $(wc -l < "$dir/overlaps") times"

# Runs that don't wait, started together: exactly one gets the lock. The one that has it keeps it until all have tried
cat > "$dir/take.sh" <<'RUN'
source scripts/lib/work-lock.sh
round=$1 runs=$2
together() { # together <what>: waits until every run has come this far. Without a pause, which would spread the starts
  local there
  echo > "$round/$1.$$"
  until there=("$round/$1".*); (( ${#there[@]} == runs )); do :; done
}
together started
! take_lock "$round/lock" take.sh || echo $$ >> "$round/got"
together tried
RUN
# take_together <what is there> <command>: the command leaves that in the round's folder, $round
take_together() {
  local i round runs=4
  for i in {1..6}; do
    round=$dir/$1.$i
    mkdir "$round"
    eval "$2"
    for _ in $(seq $runs); do bash "$dir/take.sh" "$round" $runs & done
    wait
    [[ -s "$round/got" ]] || fail "no run got the lock: $1"
    [[ $(wc -l < "$round/got") == 1 ]] || fail "$(wc -l < "$round/got") runs got the lock at once: $1"
    [[ $(cat "$round/lock") == "$(cat "$round/got")" ]] || fail "the lock names another run: $1"
  done
}
take_together no-lock :
take_together ended-run 'echo 999999 > "$round/lock"'
# $$, this test, runs, but is not called take.sh
take_together other-program 'echo $$ > "$round/lock"'
# As the server's scripts made it before #446
take_together old-folder 'mkdir "$round/lock"; echo 1 > "$round/lock/pid"; touch -d "1 hour ago" "$round/lock"'

# The first find a lock whose holder is gone: exactly one of them may take it away
mkdir -p "$dir/work"
bash -c 'echo $$' > "$dir/work/.lock"
pids=()
for _ in {1..12}; do bash "$dir/count.sh" "$dir" 2> /dev/null & pids+=($!); done
for pid in "${pids[@]}"; do wait "$pid" || fail "a run failed"; done
[[ "$(cat "$dir/count")" == 12 ]] || fail "$(cat "$dir/count") of 12 runs counted: two ran at once"
[[ ! -e "$dir/work/.lock" ]] || fail "lock left behind"

(
  source scripts/lib/work-lock.sh
  hold_lock "$dir/work/.lock"
  bash "$dir/count.sh" "$dir"
)
[[ "$(cat "$dir/count")" == 13 ]] || fail "a script started by the holder did not pass"

# While this test holds the work folder, no script gets past the lock: with nothing in the folder they would fail
echo $$ > "$dir/work/.lock"
scripts=(map-files rail-tracks station-names) runs=()
for script in "${scripts[@]}"; do
  RAIL_TILES_WORK="$dir/work" timeout 60 "scripts/$script.sh" world > "$dir/$script.log" 2>&1 & runs+=($!)
done
# The others would go on waiting for a lock that the end of this test removes
stop_all() { kill "${runs[@]}" 2> /dev/null || true; fail "$1"; }
for i in "${!scripts[@]}"; do
  script=${scripts[i]} run=${runs[i]}
  # Until it says so, however busy the machine is, or ends without
  until grep -q "Waiting for another run" "$dir/$script.log"; do
    kill -0 "$run" 2> /dev/null || stop_all "$script did not wait: $(cat "$dir/$script.log")"
    sleep 0.1
  done
  kill "$run"
  ! wait "$run" 2> /dev/null || stop_all "$script ran"
done
grep -q 'hold_lock "$WORK/.lock"' scripts/rail-tiles.sh || fail "rail-tiles takes no lock"
touch "$dir/file"
if timeout 20 bash -c 'source scripts/lib/work-lock.sh; hold_lock "$1/file/sub/.lock"' _ "$dir" 2> /dev/null; then
  fail "a lock that can't be made was held"
elif [[ $? == 124 ]]; then
  fail "waited for a lock that can't be made"
fi
echo "work-lock: OK"
