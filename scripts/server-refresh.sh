#!/usr/bin/env bash
# The data refresh on the server: what its unit does after a run, and what the owner can do by hand. provision.sh
# installs it as /usr/local/sbin/railradius-refresh and lets the admin user run it through sudo without a password:
#   sudo railradius-refresh run             start a refresh now, in the background; its report comes by mail
#   sudo railradius-refresh status          what is running, when the next run is, whether it deploys by itself
#   sudo railradius-refresh report          the last report
#   sudo railradius-refresh deploy          serve the store that is ready
#   sudo railradius-refresh release         make a held store ready, after a look at the report
#   sudo railradius-refresh accept <feed>   use a refused version of a feed in the next build anyway
#   sudo railradius-refresh back <feed>     use the version before again, until the publisher has a newer one
#   sudo railradius-refresh auto on|off     whether a run deploys what passed its checks by itself (off at first)
#   sudo railradius-refresh feeds < gtfs-feeds.txt       replace the feed list
#   sudo railradius-refresh zip <feed> < gtfs_feed.zip   put in a zip by hand, e.g. of a feed without a download URL
#   railradius-refresh finish               by the unit after each run: mails the report, and deploys if auto is on
#
# It runs as root for the admin user, so it takes only feed names, checked below, and never a path. Work on zips and
# stores is done as the refresh's own user, as in the unit.
#
# REFRESH_ROOT prefixes every path, for scripts/test/server-refresh-test.sh.
set -euo pipefail

root=${REFRESH_ROOT:-}
user=railradius-refresh
unit=railradius-refresh.service
app=$root/opt/railradius
swap=$root/usr/local/sbin/railradius-deploy-swap
config=$root/etc/railradius-refresh
dir=$root/var/lib/railradius-refresh
# There while runs deploy by themselves; root's folder, so the refresh's user can't turn it on
auto=$config/auto-deploy
mail_tries=3
mail_pause=${REFRESH_MAIL_PAUSE:-60}

say() { echo "refresh: $*"; }
die() { echo "refresh: $*" >&2; exit 1; }
usage() {
    die "usage: $0 run | status | report | deploy | release | accept <feed> | back <feed> | auto on|off | feeds | zip <feed>"
}

check_feed_name() { [[ "${1:-}" =~ ^[a-z0-9][a-z0-9.-]*$ ]] || die "not a feed name: ${1:-}"; }

as_refresh() { # as_refresh <command>...: as the refresh's user, with the unit's paths
    local setting settings=()
    while read -r setting; do settings+=("$setting"); done < <(grep -E '^[A-Z_]+=' "$config/paths.env")
    (cd / && runuser -u "$user" -- env "${settings[@]}" "$@")
}

# A running oneshot unit is "activating", which is-active doesn't count as active
idle() {
    case "$(systemctl show -p ActiveState --value "$unit")" in
        active|activating|deactivating) die "a refresh is running; try again when its mail has come" ;;
    esac
}

# Read as the refresh's user, who could make either file a link to one only root may read
report() { as_refresh cat "$dir/report.txt"; }
log_end() { as_refresh tail -n 30 "$dir/refresh.log"; }

mail_report() { # mail_report <subject> [report]: standard input first, then the report
    local text try
    text=$(cat; [[ "${2:-}" != report ]] || { echo; report 2>&1 || true; })
    for (( try = 1; try <= mail_tries; try++ )); do
        "$app/send-mail.sh" "RailRadius data refresh on $(hostname): $1" <<< "$text" && return
        (( try == mail_tries )) || sleep "$mail_pause"
    done
    say "no mail: $1"
}

is_healthy() { curl -sf --max-time 5 -o /dev/null http://127.0.0.1:8080/api/health; }

finish() {
    local out by_hand="ssh railradius sudo"
    case "${EXIT_STATUS:-unknown}" in
        0)
            if [[ ! -f "$auto" ]]; then
                mail_report "new data ready, waiting for you" report <<< "Serve it: $by_hand railradius-refresh deploy"
            elif out=$("$swap" refresh 2>&1); then
                mail_report "new data is live" report <<< "Undo: $by_hand railradius-deploy-swap rollback-data"
            elif is_healthy; then
                mail_report "NOT deployed, the data from before is served" report <<< "$out"
            else
                mail_report "THE SITE IS DOWN after a deploy that failed" report <<< "$out"
            fi ;;
        2) mail_report "HELD, needs a look" report <<< "Nothing was deployed." ;;
        # Mailed as well: a week without any mail means that the refresh itself has stopped
        3) mail_report "nothing new" report <<< "The served data is up to date with every feed that passed its checks." ;;
        *)
            mail_report "FAILED" <<EOT
The run ended with ${SERVICE_RESULT:-?} (${EXIT_CODE:-?} ${EXIT_STATUS:-?}). Nothing was deployed.

$(journalctl -u "$unit" -n 15 --no-pager -o cat 2>&1)

The end of its log:
$(log_end 2>&1)
EOT
            ;;
    esac
}

status() {
    systemctl is-active "$unit" || true
    systemctl list-timers --no-pager railradius-refresh.timer
    if [[ -f "$auto" ]]; then say "deploys by itself"; else say "waits for you before each deploy"; fi
}

addresses() { grep -cE '^[a-z0-9.-]+;https?://' "$1" 2> /dev/null || true; }

replace_feed_list() {
    local list=$config/gtfs-feeds.txt upload=$config/new new old
    rm -rf "$upload"
    mkdir "$upload"
    cat > "$upload/gtfs-feeds.txt"
    chmod 750 "$upload"
    chmod 640 "$upload/gtfs-feeds.txt"
    chown -R "root:$user" "$upload"
    # An upload that was cut off would end most downloads, and a line the app can't read all of them
    new=$(addresses "$upload/gtfs-feeds.txt") old=$(addresses "$list")
    if (( new == 0 || new * 4 < old * 3 )); then
        die "only $new addresses instead of $old; nothing changed (if that is right: sudo rm $list first)"
    fi
    as_refresh env "RAILRADIUS_REFRESH_CONFIG=$upload" "$app/data-refresh.sh" list || die "nothing changed"
    mv "$upload/gtfs-feeds.txt" "$list"
    rm -r "$upload"
    say "$new addresses in the feed list"
    systemctl enable --now railradius-refresh.timer
}

put_zip() {
    local zip=$dir/gtfs/gtfs_$1.zip
    # A zip that came after the served store was built is not the one to go back to: the one kept before stays
    # shellcheck disable=SC2016
    # A zip cut off on the way has lost its end record
    as_refresh sh -c 'mkdir -p "${1%/*}/previous" && cat > "$1.new" || exit 1
        tail -c 65557 "$1.new" | grep -qaF "$(printf "PK\005\006")" || exit 1
        served=$RAILRADIUS_SERVED_STORE.build.json
        if [ -f "$1" ] && { [ ! -f "${1%/*}/previous/${1##*/}" ] || [ ! -f "$served" ] || [ ! "$1" -nt "$served" ]; }
        then mv "$1" "${1%/*}/previous/"; fi
        mv "$1.new" "$1"' sh "$zip" || die "no whole zip received; nothing changed"
    say "put in $(basename "$zip"), $(stat -c %s "$zip") bytes; the next build uses it"
}

case "${1:-}" in
    run) idle; systemctl start --no-block "$unit"; say "started; the report comes by mail" ;;
    status) status ;;
    report) report ;;
    deploy) idle; "$swap" refresh ;;
    release) idle; as_refresh "$app/data-refresh.sh" release ;;
    accept|back) check_feed_name "${2:-}"; idle; as_refresh "$app/data-refresh.sh" "$1" "$2" ;;
    auto)
        case "${2:-}" in on) touch "$auto" ;; off) rm -f "$auto" ;; *) usage ;; esac
        status ;;
    feeds) idle; replace_feed_list ;;
    zip) check_feed_name "${2:-}"; idle; put_zip "$2" ;;
    finish) finish ;;
    *) usage ;;
esac
