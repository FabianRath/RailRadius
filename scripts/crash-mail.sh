#!/usr/bin/env bash
# Mails the owner when the railradius service stopped uncleanly (#159). systemd runs it as root after every stop of
# the service (ExecStopPost=+..., docs/HOSTING.md); it does nothing after a clean stop. It reads the SMTP settings the
# feed alerts use (SPRING_MAIL_*, RAILRADIUS_ALERTS_TO) from the service's env file, so there is no second copy of the
# login, and sends with msmtp, since the JVM is down at that moment. At most one mail per CRASH_MAIL_THROTTLE seconds.
# It always exits 0, so a mail problem never changes how systemd treats the service.
#
# systemd sets SERVICE_RESULT (success, exit-code, signal, core-dump, timeout, watchdog, ...), EXIT_CODE and
# EXIT_STATUS. The paths and tools can be overridden for scripts/test/crash-mail-test.sh.
set -uo pipefail

env_file=${CRASH_MAIL_ENV_FILE:-/etc/railradius.env}
state_dir=${CRASH_MAIL_STATE_DIR:-/var/lib/railradius-crash-mail}
throttle=${CRASH_MAIL_THROTTLE:-1800}
unit=${CRASH_MAIL_UNIT:-railradius}
msmtp=${CRASH_MAIL_MSMTP:-msmtp}
journalctl=${CRASH_MAIL_JOURNALCTL:-journalctl}
now=${CRASH_MAIL_NOW:-$(date +%s)}

result=${SERVICE_RESULT:-unknown}
[[ "$result" == success ]] && exit 0

log() { echo "crash-mail: $*" >&2; }

# The env file is systemd's format, not shell: read the keys one by one instead of sourcing it
setting() { sed -n "s/^[[:space:]]*$1=//p" "$env_file" 2>/dev/null | tail -n 1 | sed 's/^"\(.*\)"$/\1/'; }
host=$(setting SPRING_MAIL_HOST)
port=$(setting SPRING_MAIL_PORT); port=${port:-587}
user=$(setting SPRING_MAIL_USERNAME)
password=$(setting SPRING_MAIL_PASSWORD)
to=$(setting RAILRADIUS_ALERTS_TO)
from=$(setting RAILRADIUS_ALERTS_FROM); from=${from:-$user}
if [[ -z "$host" || -z "$to" ]]; then
  log "SPRING_MAIL_HOST or RAILRADIUS_ALERTS_TO not set in $env_file; no mail"
  exit 0
fi

mkdir -p "$state_dir"
stamp="$state_dir/last-mail"
last=$(cat "$stamp" 2>/dev/null || echo 0)
if (( now - last < throttle )); then
  log "$unit stopped ($result), but a mail went out $(( now - last )) s ago; none until ${throttle} s have passed"
  exit 0
fi

config=$(mktemp)
mail=$(mktemp)
trap 'rm -f "$config" "$mail"' EXIT
chmod 600 "$config"
{
  echo "host $host"
  echo "port $port"
  echo "tls on"
  [[ "$port" == 465 ]] && echo "tls_starttls off" || echo "tls_starttls on"
  if [[ -n "$user" ]]; then
    echo "auth on"
    echo "user $user"
    echo "password $password"
  fi
  echo "from ${from:-railradius@$(hostname)}"
} > "$config"

{
  echo "To: $to"
  [[ -n "$from" ]] && echo "From: $from"
  echo "Subject: RailRadius on $(hostname) stopped: $result (${EXIT_CODE:-?} ${EXIT_STATUS:-?})"
  echo "Content-Type: text/plain; charset=UTF-8"
  echo
  echo "The $unit service stopped uncleanly on $(hostname) at $(date -d "@$now" '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null || date)."
  echo "Result: $result, exit code: ${EXIT_CODE:-?}, status: ${EXIT_STATUS:-?}."
  echo "systemd starts it again (Restart=always) unless it hit StartLimitBurst; check: systemctl status $unit"
  echo "No further mail for $(( throttle / 60 )) min, even if it keeps failing."
  echo
  echo "Last 50 log lines:"
  echo
  "$journalctl" -u "$unit" -n 50 --no-pager 2>&1
} > "$mail"

if "$msmtp" -C "$config" -t < "$mail"; then
  echo "$now" > "$stamp"
  log "mailed $to: $unit stopped ($result)"
else
  log "msmtp failed; no mail sent"
fi
exit 0
