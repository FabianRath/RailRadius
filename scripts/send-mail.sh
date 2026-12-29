#!/usr/bin/env bash
# Mails the owner from the server: send-mail.sh <subject> < text. Reads the SMTP settings the feed alerts use
# (SPRING_MAIL_*, RAILRADIUS_ALERTS_TO) from the service's env file, so there is no second copy of the login, and sends
# with msmtp, as the app may be down at that moment. provision.sh installs it next to crash-mail.sh, one of its callers.
# Exit code: 0 sent, 1 failed, 2 no mail settings. The paths can be overridden for the tests in scripts/test/.
set -uo pipefail

env_file=${MAIL_ENV_FILE:-/etc/railradius.env}
msmtp=${MAIL_MSMTP:-msmtp}
subject=${1:?"usage: $0 <subject> < text"}

# The env file is systemd's format, not shell: read the keys one by one instead of sourcing it
setting() { sed -n "s/^[[:space:]]*$1=//p" "$env_file" 2>/dev/null | tail -n 1 | sed 's/^"\(.*\)"$/\1/'; }
host=$(setting SPRING_MAIL_HOST)
port=$(setting SPRING_MAIL_PORT); port=${port:-587}
user=$(setting SPRING_MAIL_USERNAME)
password=$(setting SPRING_MAIL_PASSWORD)
to=$(setting RAILRADIUS_ALERTS_TO)
from=$(setting RAILRADIUS_ALERTS_FROM); from=${from:-$user}
if [[ -z "$host" || -z "$to" ]]; then
  echo "send-mail: SPRING_MAIL_HOST or RAILRADIUS_ALERTS_TO not set in $env_file; no mail" >&2
  exit 2
fi

config=$(mktemp)
trap 'rm -f "$config"' EXIT
chmod 600 "$config"
{
  echo "host $host"
  echo "port $port"
  echo "tls on"
  # msmtp sets none by itself: a server that stops answering would hold it, and a caller's retry would never come
  echo "timeout 30"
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
  echo "Subject: $subject"
  echo "Content-Type: text/plain; charset=UTF-8"
  echo
  cat
} | "$msmtp" -C "$config" -t || { echo "send-mail: msmtp failed; no mail sent" >&2; exit 1; }
echo "send-mail: mailed $to: $subject" >&2
