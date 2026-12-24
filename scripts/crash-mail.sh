#!/usr/bin/env bash
# Mails the owner when the railradius service stopped uncleanly (#159). systemd runs it as root after every stop of
# the service (ExecStopPost=+..., docs/HOSTING.md); it does nothing after a clean stop. It sends with send-mail.sh, which
# lies next to it, at most one mail per CRASH_MAIL_THROTTLE seconds.
# It always exits 0, so a mail problem never changes how systemd treats the service.
#
# systemd sets SERVICE_RESULT (success, exit-code, signal, core-dump, timeout, watchdog, ...), EXIT_CODE and
# EXIT_STATUS. The paths and tools can be overridden for scripts/test/crash-mail-test.sh.
set -uo pipefail

state_dir=${CRASH_MAIL_STATE_DIR:-/var/lib/railradius-crash-mail}
throttle=${CRASH_MAIL_THROTTLE:-1800}
unit=${CRASH_MAIL_UNIT:-railradius}
journalctl=${CRASH_MAIL_JOURNALCTL:-journalctl}
now=${CRASH_MAIL_NOW:-$(date +%s)}

log() { echo "crash-mail: $*" >&2; }
when() { date -d "@$1" '+%Y-%m-%d %H:%M %Z' 2>/dev/null || echo "@$1"; }
snooze_file="$state_dir/snooze-until"

# Snooze, run by hand: no crash mail until a time, e.g. while the server is down and can't be fixed yet.
#   crash-mail.sh snooze 18:00 | "tomorrow 08:00" | "+6 hours"   (anything `date -d` reads; a bare time already past
#                                                                 today means tomorrow)
#   crash-mail.sh unsnooze
#   crash-mail.sh status
case "${1:-}" in
  snooze)
    [[ -n "${2:-}" ]] || { echo "Usage: $0 snooze <time>, e.g. 18:00, \"tomorrow 08:00\", \"+6 hours\"" >&2; exit 2; }
    until=$(date -d "$2" +%s 2>/dev/null) || { echo "Not a time: $2" >&2; exit 2; }
    if (( until <= now )) && [[ "$2" =~ ^[0-9]{1,2}(:[0-9]{2})?$ ]]; then until=$(( until + 86400 )); fi
    (( until > now )) || { echo "$2 is in the past" >&2; exit 2; }
    mkdir -p "$state_dir"
    echo "$until" > "$snooze_file"
    echo "Crash mail snoozed until $(when "$until")"
    exit 0 ;;
  unsnooze)
    rm -f "$snooze_file"
    echo "Crash mail on again"
    exit 0 ;;
  status)
    until=$(cat "$snooze_file" 2>/dev/null || echo 0)
    if (( until > now )); then echo "Snoozed until $(when "$until")"; else echo "On (not snoozed)"; fi
    last=$(cat "$state_dir/last-mail" 2>/dev/null || echo 0)
    (( last > 0 )) && echo "Last mail: $(when "$last")"
    exit 0 ;;
  "") ;;
  *) echo "Usage: $0 [snooze <time> | unsnooze | status]" >&2; exit 2 ;;
esac

result=${SERVICE_RESULT:-unknown}
[[ "$result" == success ]] && exit 0

until=$(cat "$snooze_file" 2>/dev/null || echo 0)
if (( now < until )); then
  log "$unit stopped ($result); crash mail snoozed until $(when "$until"), no mail"
  exit 0
fi

mkdir -p "$state_dir"
stamp="$state_dir/last-mail"
last=$(cat "$stamp" 2>/dev/null || echo 0)
if (( now - last < throttle )); then
  log "$unit stopped ($result), but a mail went out $(( now - last )) s ago; none until ${throttle} s have passed"
  exit 0
fi

# Visitor IPs (failed admin logins log them) must not leave the server in a mail (privacy notice, #4). IPv6 only as
# a compressed (::) or full 8-group address, so times like 12:34:56 stay.
redact_ips() {
  sed -E -e 's/[0-9A-Fa-f:]*::[0-9A-Fa-f:.]*|([0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}/[IP removed]/g' \
    -e 's/\b([0-9]{1,3}\.){3}[0-9]{1,3}\b/[IP removed]/g'
}

{
  echo "The $unit service stopped uncleanly on $(hostname) at $(date -d "@$now" '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null || date)."
  echo "Result: $result, exit code: ${EXIT_CODE:-?}, status: ${EXIT_STATUS:-?}."
  echo "systemd starts it again (Restart=always), waiting longer after each crash, up to 2 min; check: systemctl status $unit"
  echo "No further mail for $(( throttle / 60 )) min, even if it keeps failing."
  echo "Can't fix it soon? Snooze these mails: sudo $(realpath "$0" 2>/dev/null || echo "$0") snooze 18:00"
  echo "(or \"tomorrow 08:00\", \"+6 hours\"; unsnooze / status likewise)"
  echo
  echo "Last 50 log lines:"
  echo
  "$journalctl" -u "$unit" -n 50 --no-pager 2>&1 | redact_ips
} | "$(dirname "$0")/send-mail.sh" \
  "RailRadius on $(hostname) stopped: $result (${EXIT_CODE:-?} ${EXIT_STATUS:-?})" && echo "$now" > "$stamp"
exit 0
