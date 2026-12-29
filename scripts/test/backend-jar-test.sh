#!/usr/bin/env bash
# Checks backend_jar (scripts/lib/backend-jar.sh) with a stand-in for Maven in a small copy of the repo: it packages when
# a source is newer and only then, never passes on the jar of a packaging that failed, was cut off or ran while a source
# was saved.
# Usage: scripts/test/backend-jar-test.sh
source "$(dirname "$0")/lib.sh"
root=$PWD
mkdir -p "$dir/bin" "$dir/repo/backend/src/main"
# "Compiles" the source into a class file and packs that; keeps a class that is as new as its source, as Maven does.
# hook: a script to run between the two
cat > "$dir/bin/mvn" <<'MVN'
#!/bin/bash
set -e
echo run >> ../runs
[[ ! -f ../broken ]] || exit 1
mkdir -p backend/target/classes
class=backend/target/classes/A.class
[[ -f "$class" && ! backend/src/main/A.java -nt "$class" ]] || cp backend/src/main/A.java "$class"
if [[ -f ../hook ]]; then source ../hook; fi
cp "$class" backend/target/railradius-backend-1.jar
MVN
chmod +x "$dir/bin/mvn"
export PATH="$dir/bin:$PATH"
cd "$dir/repo"
echo one > backend/src/main/A.java
touch backend/pom.xml

# The world's tracks need the Europe extract, which the world's tiles don't download: the hint names the call that does
hint=$(bash -c 'cd "$1" && source scripts/lib/backend-jar.sh && WORK="$2" && current_copy europe rail world' _ "$root" \
  "$dir/work" 2>&1) && fail "a copy without its extract"
grep -q 'run scripts/rail-tiles.sh europe extracts first' <<< "$hint" || fail "the hint does not fetch Europe: $hint"
# As the scripts call it: prints what the jar holds
call() { bash -c 'set -euo pipefail; source "$1/scripts/lib/backend-jar.sh"; jar=$(backend_jar); cat "$jar"' _ "$root"; }
expect() { # expect <content> <Maven runs since the last time> <what is tested>
  local got runs
  got=$(call 2> /dev/null) || fail "$3: failed"
  runs=$(wc -l < ../runs 2> /dev/null || echo 0)
  [[ "$got" == "$1" ]] || fail "$3: jar holds '$got', not '$1'"
  (( runs == $2 )) || fail "$3: Maven ran $runs times, not $2"
  rm -f ../runs; touch ../runs
}
touch ../runs
expect one 1 "no jar yet"
expect one 0 "nothing changed"
sleep 0.1; echo two > backend/src/main/A.java
expect two 1 "source changed"

# A packaging that fails: no jar, not even the old one, now and next time
sleep 0.1; echo three > backend/src/main/A.java; touch ../broken
for _ in 1 2; do ! call > /dev/null 2>&1 || fail "the old jar was used after a failed packaging"; done
rm ../broken ../runs; touch ../runs
expect three 1 "after a failed packaging"

# A source saved after it was compiled and before the jar is finished; the class ends up newer than the source
sleep 0.1; echo four > backend/src/main/A.java
cat > ../hook <<'HOOK'
echo five > backend/src/main/A.java
touch -d '+5 seconds' "$class"
rm ../hook
HOOK
expect five 2 "source saved while Maven ran"
expect five 0 "after that"

# Cut off with a broken jar in place, which is newer than every source
sleep 0.1; echo six > backend/src/main/A.java
echo 'echo half > backend/target/railradius-backend-1.jar; rm ../hook; exit 1' > ../hook
! call > /dev/null 2>&1 || fail "a packaging that was cut off was taken for finished"
rm ../runs; touch ../runs
expect six 1 "after a packaging that was cut off"
# Packaged by hand meanwhile, or damaged: another jar than the last one from here
echo half > backend/target/railradius-backend-1.jar
expect six 1 "another jar in place"
# A deleted resource does not make every later call package again
echo x > backend/src/main/extra.txt; expect six 1 "resource added"
rm backend/src/main/extra.txt; expect six 1 "resource deleted"; expect six 0 "after that"
[[ ! -e backend/target/.packaging.lock ]] || fail "packaging lock left behind"

# A source dated in the future is newer than every packaging
touch -d '+1 day' backend/src/main/A.java
! timeout 30 bash -c 'source "$1/scripts/lib/backend-jar.sh"; backend_jar' _ "$root" > /dev/null 2> ../future.log \
  || fail "a source in the future was accepted"
[[ "$(wc -l < ../runs)" == 2 ]] || fail "source in the future: Maven ran $(wc -l < ../runs) times, not 2"
grep -q 'backend/src/main/A.java is newer' ../future.log || fail "source in the future not named: $(cat ../future.log)"
touch backend/src/main/A.java; rm ../runs; touch ../runs
expect six 1 "after the time was put right"

# Two packagings at once, one after the other: the stand-in fails when another is at work
sleep 0.1; echo seven > backend/src/main/A.java
echo 'mkdir ../busy || exit 1; sleep 1; rmdir ../busy' > ../hook
call > ../one.log 2>&1 & one=$!
call > ../two.log 2>&1 || fail "second of two packagings: $(cat ../two.log)"
wait "$one" || fail "first of two packagings: $(cat ../one.log)"
[[ "$(wc -l < ../runs)" == 1 ]] || fail "two calls at once: Maven ran $(wc -l < ../runs) times, not once"
rm ../hook

# A mistyped area is refused before anything is touched: it would build the dev area over the files of the others
printf '#!/bin/bash\nexit 1\n' > "$dir/bin/curl"
chmod +x "$dir/bin/curl"
for script in map-files rail-tiles rail-tracks station-names; do
  ! out=$(RAIL_TILES_WORK="$dir/work" "$root/scripts/$script.sh" wolrd 2>&1) || fail "$script took the area 'wolrd'"
  grep -q "Unknown area 'wolrd'" <<< "$out" || fail "$script did not refuse the area 'wolrd': $out"
done
echo "backend-jar: OK"
