#!/usr/bin/env bash
# Checks scripts/server-refresh.sh in a fake root with stand-ins for systemd, runuser, the swap script and the mail:
# what is mailed and deployed after each outcome of a run, and that a bad name or an empty feed list changes nothing.
# Usage: scripts/test/server-refresh-test.sh
source "$(dirname "$0")/lib.sh"
root=$dir/root
bin=$dir/bin
export CALLS=$dir/calls MAIL=$dir/mail
calls=$CALLS
config=$root/etc/railradius-refresh
state=$root/var/lib/railradius-refresh
mkdir -p "$bin" "$config" "$state/gtfs" "$root/opt/railradius" "$root/usr/local/sbin"
cp deploy/railradius-refresh.env "$config/paths.env"
echo 'the report' > "$state/report.txt"
echo 'the log' > "$state/refresh.log"

stub "$bin/systemctl" '[[ $1 != show ]] || echo "${ACTIVE:-inactive}"'
stub "$bin/journalctl" 'echo "the journal"'
stub "$bin/curl" '[[ -z "${DOWN:-}" ]]'
stub "$bin/chown"
# runs the command as whoever runs the test
stub "$bin/runuser" 'shift 3; exec "$@"'
stub "$root/opt/railradius/data-refresh.sh" 'echo "in $RAILRADIUS_REFRESH_DIR" >> "$CALLS"
[[ $1 != list ]] || ! grep -q unreadable "$RAILRADIUS_REFRESH_CONFIG/gtfs-feeds.txt"'
stub "$root/usr/local/sbin/railradius-deploy-swap" 'echo "swap says"; [[ -z "${SWAP_FAILS:-}" ]]'
stub "$root/opt/railradius/send-mail.sh" '{ echo "Subject: $1"; cat; } > "$MAIL"; [[ -z "${MAIL_FAILS:-}" ]]'

run() { : > "$CALLS"; PATH="$bin:$PATH" REFRESH_ROOT=$root REFRESH_MAIL_PAUSE=0 scripts/server-refresh.sh "$@" > "$dir/out" 2>&1; }
finish() { rm -f "$MAIL"; EXIT_STATUS=$1 SERVICE_RESULT=${2:-success} EXIT_CODE=exited run finish; }
fail() { echo "FAIL: $1" >&2; cat "$dir/out" >&2; exit 1; }
called() { grep -q -- "$1" "$CALLS"; }
mailed() { grep -q -- "$1" "$MAIL"; }

# Until it is turned on, a run never deploys
finish 0
mailed "new data ready, waiting for you" && mailed "railradius-refresh deploy" && mailed "the report" || fail "no mail"
! called "railradius-deploy-swap" || fail "deployed without being turned on"

run auto on
finish 0
called "^railradius-deploy-swap refresh$" && mailed "new data is live" && mailed "rollback-data" || fail "not deployed"
SWAP_FAILS=1 finish 0
mailed "NOT deployed" && mailed "swap says" || fail "a failed deploy not mailed"
SWAP_FAILS=1 DOWN=1 finish 0
mailed "THE SITE IS DOWN" && ! mailed "data from before is served" || fail "the mail does not say that the site is down"
finish 2
mailed HELD && mailed "the report" && ! called "railradius-deploy-swap" || fail "a held store not only mailed"
finish 3
mailed "nothing new" && mailed "the report" && ! called "railradius-deploy-swap" || fail "nothing new not only mailed"
for outcome in "1 exit-code" "KILL oom-kill" "TERM timeout"; do
    # shellcheck disable=SC2086
    finish $outcome
    mailed FAILED && mailed "${outcome#* }" && mailed "the log" && mailed "the journal" && ! called "railradius-deploy-swap" \
        || fail "failure '$outcome' not only mailed"
done
MAIL_FAILS=1 finish 0 || fail "a mail that fails stopped the deploy"
called "^railradius-deploy-swap refresh$" || fail "not deployed because of the mail"
[[ $(grep -c "^send-mail.sh" "$CALLS") == 3 ]] || fail "a mail that fails is not tried again"
mv "$state/report.txt" "$dir/kept"
finish 0 && mailed "new data is live" || fail "a missing report stopped the deploy"
mv "$dir/kept" "$state/report.txt"
run auto off
[[ ! -e "$config/auto-deploy" ]] || fail "still deploys by itself"

run accept serbia
called "^data-refresh.sh accept serbia$" && called "^in /var/lib/railradius-refresh$" || fail "accept without the unit's paths"
for name in "" "../x" "a b" "-x" 'x;y'; do
    ! run accept "$name" || fail "accepted the feed name '$name'"
    ! run zip "$name" < /dev/null || fail "accepted the zip name '$name'"
done
for command in run deploy release feeds "accept serbia" "back serbia" "zip serbia"; do
    # shellcheck disable=SC2086
    ! ACTIVE=activating run $command < /dev/null || fail "'$command' during a run"
done
! run something || fail "accepted an unknown command"

echo 'zeta;https://example.net/zeta.zip' > "$dir/feeds"
run feeds < "$dir/feeds"
cmp -s "$dir/feeds" "$config/gtfs-feeds.txt" || fail "feed list not replaced"
called "systemctl enable --now railradius-refresh.timer" || fail "not scheduled with the feed list"
! run feeds < /dev/null || fail "accepted an empty feed list"
for feed in a b c d e f g; do echo "$feed;https://example.net/$feed.zip"; done >> "$dir/feeds"
printf '# a comment\n\nzeta;hold;2027-01-31;the new zip is the old timetable\n' >> "$dir/feeds"
run feeds < "$dir/feeds" || fail "a list with holds and comments refused"
! head -n 4 "$dir/feeds" | run feeds || fail "accepted half a feed list"
! { cat "$dir/feeds"; echo "unreadable"; } | run feeds || fail "accepted a line the app can't read"
cmp -s "$dir/feeds" "$config/gtfs-feeds.txt" || fail "a refused upload replaced the feed list"

# Ends as a zip does, with the record of its entries
a_zip() { printf '%s PK\005\006%018d' "$1" 0; }
a_zip zipped > "$dir/zip"
run zip vietnam < "$dir/zip"
cmp -s "$state/gtfs/gtfs_vietnam.zip" "$dir/zip" || fail "zip not put in"
! run zip vietnam < /dev/null || fail "accepted an empty zip"
cmp -s "$state/gtfs/gtfs_vietnam.zip" "$dir/zip" || fail "an empty upload replaced the zip"
! echo "cut off halfway" | run zip vietnam 2> /dev/null || fail "accepted a zip that is cut off"
cmp -s "$state/gtfs/gtfs_vietnam.zip" "$dir/zip" || fail "a cut off upload replaced the zip"
a_zip newer | run zip vietnam
cmp -s "$state/gtfs/previous/gtfs_vietnam.zip" "$dir/zip" || fail "the zip from before is not kept"
cp "$state/gtfs/gtfs_vietnam.zip" "$dir/newer"
# A second upload before a build: the served store still holds the first zip
echo "RAILRADIUS_SERVED_STORE=$dir/served.bin" >> "$config/paths.env"
touch -d '2026-01-02' "$dir/served.bin.build.json"
touch -d '2026-01-01' "$state/gtfs/gtfs_vietnam.zip"
a_zip second | run zip vietnam
cmp -s "$state/gtfs/previous/gtfs_vietnam.zip" "$dir/newer" || fail "the zip the served store holds is not kept"
a_zip third | run zip vietnam
cmp -s "$state/gtfs/previous/gtfs_vietnam.zip" "$dir/newer" || fail "a zip that was never served replaced the served one"
echo "server-refresh: all checks passed"
