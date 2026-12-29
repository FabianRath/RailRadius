#!/usr/bin/env bash
# Checks scripts/crash-mail.sh (#159) with stand-ins for msmtp and journalctl: no mail after a clean stop, one mail
# with the reason and the log tail after a crash, none within the throttle window, one again after it.
# Usage: scripts/test/crash-mail-test.sh
source "$(dirname "$0")/lib.sh"

cat > "$dir/env" <<'EOF'
RAILRADIUS_ADMIN_TOKEN=abc
SPRING_MAIL_HOST=smtp.example.com
SPRING_MAIL_USERNAME=sender@example.com
SPRING_MAIL_PASSWORD=app pass word
RAILRADIUS_ALERTS_TO=owner@example.com
EOF
cat > "$dir/msmtp" <<EOF
#!/bin/bash
cp "\$2" "$dir/config.\$\$"; cat > "$dir/mail.\$\$"
EOF
cat > "$dir/journalctl" <<'EOF'
#!/bin/bash
echo "journal line for $*"
echo "Nov 29 12:34:56 Failed admin login from 203.0.113.7, 2001:db8::1, ::ffff:198.51.100.2, 2001:db8:0:0:0:0:0:5"
EOF
chmod +x "$dir/msmtp" "$dir/journalctl"

run() {
  MAIL_ENV_FILE="$dir/env" CRASH_MAIL_STATE_DIR="$dir/state" MAIL_MSMTP="$dir/msmtp" \
    CRASH_MAIL_JOURNALCTL="$dir/journalctl" CRASH_MAIL_THROTTLE=1800 CRASH_MAIL_NOW="$1" \
    SERVICE_RESULT="$2" EXIT_CODE=killed EXIT_STATUS=KILL scripts/crash-mail.sh 2>/dev/null
}
mails() { find "$dir" -maxdepth 1 -name 'mail.*' | wc -l | tr -d ' '; }

run 1000000 success
[[ $(mails) == 0 ]] || fail "mailed after a clean stop"

run 1000000 signal
[[ $(mails) == 1 ]] || fail "no mail after a crash"
mail=$(cat "$dir"/mail.*)
grep -q '^To: owner@example.com' <<< "$mail" || fail "wrong recipient"
grep -q '^Subject: .*stopped: signal (killed KILL)' <<< "$mail" || fail "no reason in subject"
grep -q 'journal line for -u railradius -n 50 --no-pager' <<< "$mail" || fail "no log tail"
grep -qx 'Nov 29 12:34:56 Failed admin login from \[IP removed\], \[IP removed\], \[IP removed\], \[IP removed\]' \
  <<< "$mail" || fail "IPs not removed from the log tail, or the time removed with them"
config=$(cat "$dir"/config.*)
grep -qx 'password app pass word' <<< "$config" || fail "password not passed on"
grep -qx 'tls_starttls on' <<< "$config" || fail "no STARTTLS on 587"
grep -qx 'timeout 30' <<< "$config" || fail "no network timeout"

run 1000600 signal
[[ $(mails) == 1 ]] || fail "mailed within the throttle window"

run 1001900 exit-code
[[ $(mails) == 2 ]] || fail "no mail after the throttle window"

grep -q 'snooze 18:00' "$dir"/mail.* || fail "mail does not say how to snooze"

# Snooze: no mail until the given time, even past the throttle window; mail again after it or after unsnooze
snooze() {
  CRASH_MAIL_STATE_DIR="$dir/state" CRASH_MAIL_NOW="$1" scripts/crash-mail.sh "${@:2}"
}
snooze 1001900 snooze @1030000 > /dev/null
[[ $(snooze 1001900 status) == "Snoozed until"* ]] || fail "status does not show the snooze"
run 1010000 signal
[[ $(mails) == 2 ]] || fail "mailed while snoozed"
run 1030100 signal
[[ $(mails) == 3 ]] || fail "no mail after the snooze ended"
snooze 1030100 snooze @1100000 > /dev/null
snooze 1030100 unsnooze > /dev/null
run 1040000 signal
[[ $(mails) == 4 ]] || fail "still snoozed after unsnooze"
mv "$dir/msmtp" "$dir/working-msmtp"
printf '#!/bin/bash\ncat > /dev/null\nexit 1\n' > "$dir/msmtp"
chmod +x "$dir/msmtp"
run 1050000 signal || fail "a mail that could not be sent changes how systemd sees the stop"
mv "$dir/working-msmtp" "$dir/msmtp"
[[ $(cat "$dir/state/last-mail") == 1040000 ]] || fail "a mail that was never sent counts for the throttle"
! snooze 1030100 snooze "not a time" 2> /dev/null || fail "accepted a bad time"
# A bare time already past today means tomorrow
now=$(date +%s)
until=$(snooze "$now" snooze "$(date -d '-1 hour' +%H:%M)" > /dev/null; cat "$dir/state/snooze-until")
(( until > now && until - now <= 86400 )) || fail "past time of day not moved to tomorrow"

# send-mail.sh on the other port, with a value in quotes as systemd's env files allow
printf '%s\n' SPRING_MAIL_HOST=smtp.example.com SPRING_MAIL_PORT=465 SPRING_MAIL_USERNAME=sender@example.com \
  'SPRING_MAIL_PASSWORD="quoted word"' RAILRADIUS_ALERTS_TO=owner@example.com > "$dir/env465"
rm "$dir"/config.*
MAIL_ENV_FILE="$dir/env465" MAIL_MSMTP="$dir/msmtp" scripts/send-mail.sh test <<< body 2> /dev/null
grep -qx 'tls_starttls off' "$dir"/config.* || fail "STARTTLS on 465"
grep -qx 'password quoted word' "$dir"/config.* || fail "quotes passed on with the password"
echo "crash-mail: all checks passed"
