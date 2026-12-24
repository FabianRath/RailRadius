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

idle() { ! systemctl is-active --quiet "$unit" || die "a refresh is running; try again when its mail has come"; }

# Read as the refresh's user, who could make either file a link to one only root may read
report() { as_refresh cat "$dir/report.txt"; }
log_end() { as_refresh tail -n 30 "$dir/refresh.log"; }

mail_report() { # mail_report <subject> [report]: standard input first, then the report
    { cat; [[ "${2:-}" != report ]] || { echo; report 2>&1 || true; }; } \
        | "$app/send-mail.sh" "RailRadius data refresh on $(hostname): $1" || say "no mail: $1"
}

finish() {
    local out by_hand="ssh railradius sudo"
    case "${EXIT_STATUS:-unknown}" in
        0)
            if [[ ! -f "$auto" ]]; then
                mail_report "new data ready, waiting for you" report <<< "Serve it: $by_hand railradius-refresh deploy"
            elif out=$("$swap" refresh 2>&1); then
                mail_report "new data is live" report <<< "Undo: $by_hand railradius-deploy-swap rollback-data"
            else
                mail_report "NOT deployed, the data from before is served" report <<< "$out"
            fi ;;
        2) mail_report "HELD, needs a look" report <<< "Nothing was deployed." ;;
        # Mailed as well: a week without any mail means that the refresh itself has stopped
        3) mail_report "nothing new" <<< "No feed has a newer version that passed its checks." ;;
        *)
            mail_report "FAILED" <<EOT
The run ended with ${SERVICE_RESULT:-?} (${EXIT_CODE:-?} ${EXIT_STATUS:-?}). The data from before is served.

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

replace_feed_list() {
    local list=$config/gtfs-feeds.txt
    cat > "$list.new"
    chmod 640 "$list.new"
    chown "root:$user" "$list.new"
    # At least one line of each form the app reads; a cut-off or empty upload must not end every download
    grep -qE '^[a-z0-9-]+;https?://' "$list.new" || { rm "$list.new"; die "no feed in the list; nothing changed"; }
    mv "$list.new" "$list"
    say "$(grep -cE '^[a-z0-9-]+;https?://' "$list") addresses in the feed list"
    systemctl enable --now railradius-refresh.timer
}

put_zip() {
    local zip=$dir/gtfs/gtfs_$1.zip
    # shellcheck disable=SC2016
    as_refresh sh -c 'mkdir -p "${1%/*}" && cat > "$1.new" && mv "$1.new" "$1"' sh "$zip"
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
    feeds) replace_feed_list ;;
    zip) check_feed_name "${2:-}"; idle; put_zip "$2" ;;
    finish) finish ;;
    *) usage ;;
esac
