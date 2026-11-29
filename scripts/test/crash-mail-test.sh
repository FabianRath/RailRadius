#!/usr/bin/env bash
# Checks scripts/crash-mail.sh (#159) with stand-ins for msmtp and journalctl: no mail after a clean stop, one mail
# with the reason and the log tail after a crash, none within the throttle window, one again after it.
# Usage: scripts/test/crash-mail-test.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT

cat > "$dir/env" <<'EOF'
RAILRADIUS_ADMIN_TOKEN=abc
SPRING_MAIL_HOST=smtp.example.com
SPRING_MAIL_USERNAME=sender@example.com
SPRING_MAIL_PASSWORD=app pass word
RAILRADIUS_ALERTS_TO=owner@example.com
EOF
cat > "$dir/msmtp" <<EOF
#!/usr/bin/env bash
cp "\$2" "$dir/config.\$\$"; cat > "$dir/mail.\$\$"
EOF
printf '#!/usr/bin/env bash\necho "journal line for $*"\n' > "$dir/journalctl"
chmod +x "$dir/msmtp" "$dir/journalctl"

run() {
  CRASH_MAIL_ENV_FILE="$dir/env" CRASH_MAIL_STATE_DIR="$dir/state" CRASH_MAIL_MSMTP="$dir/msmtp" \
    CRASH_MAIL_JOURNALCTL="$dir/journalctl" CRASH_MAIL_THROTTLE=1800 CRASH_MAIL_NOW="$1" \
    SERVICE_RESULT="$2" EXIT_CODE=killed EXIT_STATUS=KILL scripts/crash-mail.sh 2>/dev/null
}
fail() { echo "FAIL: $1" >&2; exit 1; }
mails() { find "$dir" -maxdepth 1 -name 'mail.*' | wc -l | tr -d ' '; }

run 1000000 success
[[ $(mails) == 0 ]] || fail "mailed after a clean stop"

run 1000000 signal
[[ $(mails) == 1 ]] || fail "no mail after a crash"
mail=$(cat "$dir"/mail.*)
grep -q '^To: owner@example.com' <<< "$mail" || fail "wrong recipient"
grep -q '^Subject: .*stopped: signal (killed KILL)' <<< "$mail" || fail "no reason in subject"
grep -q 'journal line for -u railradius -n 50 --no-pager' <<< "$mail" || fail "no log tail"
config=$(cat "$dir"/config.*)
grep -qx 'password app pass word' <<< "$config" || fail "password not passed on"
grep -qx 'tls_starttls on' <<< "$config" || fail "no STARTTLS on 587"

run 1000600 signal
[[ $(mails) == 1 ]] || fail "mailed within the throttle window"

run 1001900 exit-code
[[ $(mails) == 2 ]] || fail "no mail after the throttle window"

echo "crash-mail: all checks passed"
