#!/usr/bin/env bash
# Checks scripts/provision.sh (#157) in a fake root with stand-ins for apt, systemd, ufw, sshd, caddy and the user
# tools: a first run writes every file and restarts what it changed, a second run changes and restarts nothing, the
# env file is never overwritten, SSH stays as it is without a key or when sshd -t refuses, a bad domain is refused.
# Not covered: the real packages, services and firewall; that is the run on a fresh server (docs/HOSTING.md).
# Usage: scripts/test/provision-test.sh
source "$(dirname "$0")/lib.sh"
root=$dir/root
bin=$dir/bin
calls=$dir/calls
mkdir -p "$root/etc/ufw" "$root/home/admin/.ssh" "$bin"
echo 'ID=ubuntu' > "$root/etc/os-release"
printf '*filter\n:ufw-before-input - [0:0]\n-A ufw-before-input -i lo -j ACCEPT\nCOMMIT\n' > "$root/etc/ufw/before.rules"
printf '*filter\n:ufw6-before-input - [0:0]\n-A ufw6-before-input -i lo -j ACCEPT\nCOMMIT\n' > "$root/etc/ufw/before6.rules"
echo 'ssh-ed25519 AAAA admin@laptop' > "$root/home/admin/.ssh/authorized_keys"

stub apt-get 'echo "apt-get frontend=${DEBIAN_FRONTEND:-}" >> "'"$calls"'"; [[ $1 != update || -z "${UPDATE_FAIL:-}" ]]'
stub debconf-set-selections 'echo "debconf $(cat)" >> "'"$calls"'"'
stub chown
stub systemctl "case \"\$*\" in is-enabled*) [[ ! -f '$dir/rsyslog-off' ]];; disable*rsyslog*) touch '$dir/rsyslog-off';; esac"
stub ufw
stub caddy
stub sshd '[[ -z "${SSHD_FAIL:-}" ]]'
stub curl 'echo "deb [signed-by=/usr/share/keyrings/caddy-stable-archive-keyring.gpg] https://example/caddy any main"'
stub gpg 'cat > /dev/null; mkdir -p "$(dirname "$3")"; echo key > "$3"'
stub useradd "touch '$dir/user.'\"\${*: -1}\""
stub id "[[ \$1 == -u ]] && echo 0 || [[ -f '$dir/user.'\$1 ]]"
stub getent 'echo "$2:x:1000:1000::/home/$2:/bin/bash"'
stub visudo '[[ -z "${VISUDO_FAIL:-}" ]]'

run() {
  : > "$calls"
  (( $# )) || set -- rr.example.net
  PATH="$bin:$PATH" PROVISION_ROOT=$root SUDO_USER=${SUDO_USER:-admin} scripts/provision.sh "$@"
}
called() { grep -qx -- "$1" "$calls"; }
same() { cmp -s "$1" "$root$2" || fail "$2 is not $1"; }

out=$(run)
sed 's/railradius\.example\.org/rr.example.net/' deploy/railradius.service > "$dir/unit"
same "$dir/unit" /etc/systemd/system/railradius.service
grep -q '^Environment=RAILRADIUS_ALLOWED_HOSTS=rr\.example\.net$' "$root/etc/systemd/system/railradius.service" \
  || fail "domain not in the unit"
same deploy/railradius.env.example /etc/railradius.env
same deploy/journald.conf /etc/systemd/journald.conf.d/railradius.conf
same deploy/sshd.conf /etc/ssh/sshd_config.d/10-railradius.conf
same scripts/crash-mail.sh /opt/railradius/crash-mail.sh
grep -q '^rr\.example\.net {$' "$root/etc/caddy/Caddyfile" || fail "domain not in the Caddyfile"
! grep -q example.org "$root/etc/caddy/Caddyfile" || fail "placeholder domain left in the Caddyfile"
[[ -d "$root/opt/railradius/data" ]] || fail "no data directory"
# The app's user owns only what the app writes: root runs files from the app's folder (crash-mail.sh), and visitors
# run the frontend's scripts (GHSA-x7ww-3jj4-m2gh)
called "chown root:root $root/opt/railradius" || fail "app folder not root's"
called "chown railradius:railradius $root/opt/railradius/data" || fail "data/ not the app user's"
called "chown -hR root:root $root/opt/railradius/frontend" || fail "frontend/ not root's"
! grep -qE "chown railradius:railradius .*/(frontend|railradius)( |$)" "$calls" \
  || fail "frontend/ or the app folder given to the app's user"
# Before -jar, as what follows the jar goes to the app, not to Java
grep -qE '^ExecStart=/usr/bin/java .*-Djdk\.virtualThreadScheduler\.parallelism=256 .*-jar ' \
  "$root/etc/systemd/system/railradius.service" || fail "the app runs without its 256 real threads"
grep -q '^ProtectSystem=strict$' "$root/etc/systemd/system/railradius.service" || fail "unit not sandboxed"
grep -q '^ReadWritePaths=/opt/railradius/data$' "$root/etc/systemd/system/railradius.service" \
  || fail "sandbox does not leave data/ writable"
grep -qE '^\s*admin off$' "$root/etc/caddy/Caddyfile" || fail "Caddy's admin API not turned off"
[[ $(grep -c 'connlimit-above' "$root/etc/ufw/before.rules") == 1 ]] || fail "connection cap not added once"
[[ $(tail -n 1 "$root/etc/ufw/before.rules") == COMMIT ]] || fail "connection cap not before COMMIT"
grep -q -- '-A ufw6-before-input .*--connlimit-mask 64 ' "$root/etc/ufw/before6.rules" || fail "no IPv6 connection cap"
[[ $(tail -n 1 "$root/etc/ufw/before6.rules") == COMMIT ]] || fail "IPv6 connection cap not before COMMIT"
called "useradd --system --home-dir /opt/railradius --no-create-home --shell /usr/sbin/nologin railradius" \
  || fail "no system user"
called "apt-get update -q" || fail "no apt update after adding Caddy's repository"
called "debconf msmtp msmtp/apparmor boolean false" || fail "msmtp's AppArmor question not answered"
called "apt-get frontend=noninteractive" || fail "apt-get install may ask questions"
grep -q "apt-get install .* nano$" "$calls" || fail "nano not installed"
grep -q "apt-get install .* brotli " "$calls" || fail "brotli not installed"
called "systemctl enable railradius" || fail "unit not enabled"
! grep -q 'systemctl \(start\|restart\) railradius' "$calls" || fail "started without a jar"
called "systemctl restart caddy" || fail "Caddy not restarted"
! called "systemctl reload caddy" || fail "Caddy reloaded: that needs the admin API"
called "systemctl try-reload-or-restart ssh" || fail "sshd not reloaded"
called "systemctl restart systemd-journald" || fail "journald not restarted"
called "systemctl disable --now rsyslog.service syslog.socket" || fail "rsyslog still keeps a second log"
# The SSH rule must be in before the firewall is enabled
[[ $(grep -n 'ufw limit 22/tcp' "$calls" | cut -d: -f1) -lt $(grep -n 'ufw --force enable' "$calls" | cut -d: -f1) ]] \
  || fail "firewall enabled before the SSH rule"
grep -q 'fill in every CHANGE_ME' <<< "$out" || fail "no reminder to fill in the env file"
# Deploy access (#182): the swap script outside the app's folder, incoming/ for the admin, sudo for exactly it
same scripts/deploy-swap.sh /usr/local/sbin/railradius-deploy-swap
swap=/usr/local/sbin/railradius-deploy-swap
[[ $(cat "$root/etc/sudoers.d/railradius-deploy") == "admin ALL=(root) NOPASSWD: $swap \"\", $swap rollback, $swap rollback-data, /usr/local/sbin/railradius-refresh" ]] \
  || fail "sudo rule is not exactly the swap script and the refresh"
called "chown admin:admin $root/var/lib/railradius-deploy/incoming" || fail "incoming not the admin's"
called "chown root:root $root/var/lib/railradius-deploy" || fail "deploy state not root's"
# The data refresh: its own user, who can't change what root runs, and no timer before there is a feed list
same scripts/server-refresh.sh /usr/local/sbin/railradius-refresh
same scripts/data-refresh.sh /opt/railradius/data-refresh.sh
same scripts/send-mail.sh /opt/railradius/send-mail.sh
# What the deploy swap and the refresh share; root sources it, so it must be root's
same scripts/lib/work-lock.sh /opt/railradius/lib/work-lock.sh
called "chown root:root $root/opt/railradius/lib/work-lock.sh" || fail "the shared lock script is not root's"
same deploy/railradius-refresh.service /etc/systemd/system/railradius-refresh.service
same deploy/railradius-refresh.timer /etc/systemd/system/railradius-refresh.timer
same deploy/railradius-refresh.env /etc/railradius-refresh/paths.env
called "useradd --system --home-dir /var/lib/railradius-refresh --no-create-home --shell /usr/sbin/nologin railradius-refresh" \
  || fail "no user for the refresh"
called "chown railradius-refresh:railradius-refresh $root/var/lib/railradius-refresh" || fail "refresh folder not its user's"
called "chown root:railradius-refresh $root/etc/railradius-refresh" || fail "feed list folder not root's"
! grep -q "systemctl .*refresh.timer" "$calls" || fail "refresh scheduled without a feed list"

out=$(run)
! grep -q 'wrote' <<< "$out" || fail "second run wrote files: $(grep wrote <<< "$out")"
for c in useradd "restart caddy" "restart systemd-journald" "disable --now rsyslog" \
  "try-reload-or-restart ssh"; do
  ! grep -q "$c" "$calls" || fail "second run ran $c"
done
[[ $(grep -c 'connlimit-above' "$root/etc/ufw/before.rules") == 1 ]] || fail "connection cap added twice"
[[ $(grep -c 'connlimit-above' "$root/etc/ufw/before6.rules") == 1 ]] || fail "IPv6 connection cap added twice"

# A cap changed in the script replaces the one in the rules file, which the older script's mark does not keep
sed -i 's/connlimit-above 100 /connlimit-above 50 /' "$root/etc/ufw/before.rules"
run > /dev/null
grep -q 'connlimit-above 100 ' "$root/etc/ufw/before.rules" || fail "changed connection cap not written"
[[ $(grep -c 'connlimit' "$root/etc/ufw/before.rules") == $(grep -c 'connlimit' "$root/etc/ufw/before6.rules") ]] \
  || fail "old connection cap or a second mark left"
[[ $(tail -n 1 "$root/etc/ufw/before.rules") == COMMIT ]] || fail "COMMIT lost with the old cap"
sed -i '/connlimit-above/d' "$root/etc/ufw/before.rules"
run > /dev/null
grep -q 'connlimit-above 100 ' "$root/etc/ufw/before.rules" || fail "removed connection cap not written again"
[[ $(tail -n 1 "$root/etc/ufw/before.rules") == COMMIT ]] || fail "COMMIT lost with a mark without its rule"

echo 'zeta;https://example.net/zeta.zip' > "$root/etc/railradius-refresh/gtfs-feeds.txt"
# A .prev frontend from a deploy before GHSA-x7ww-3jj4-m2gh, the app user's, becomes root's too
mkdir -p "$root/opt/railradius/frontend.prev"
run > /dev/null
called "systemctl enable --now railradius-refresh.timer" || fail "refresh not scheduled"
[[ $(cat "$root/etc/railradius-refresh/gtfs-feeds.txt") == zeta* ]] || fail "feed list overwritten"
called "chown -hR root:root $root/opt/railradius/frontend.prev" || fail "older frontend.prev not made root's"

# Filled-in env file is kept; with a jar the service is started, and restarted only when its unit changed
sed -i 's/=CHANGE_ME/=secret/' "$root/etc/railradius.env"
grep -q '^#.*CHANGE_ME' "$root/etc/railradius.env" || fail "template comment no longer names CHANGE_ME"
touch "$root/opt/railradius/railradius.jar"
out=$(run)
grep -q '^RAILRADIUS_ADMIN_TOKEN=secret$' "$root/etc/railradius.env" || fail "env file overwritten"
! grep -q CHANGE_ME <<< "$out" || fail "reminder despite a filled-in env file"
called "systemctl start railradius" || fail "not started with a jar"
echo '# old' > "$root/etc/systemd/system/railradius.service"
sed -i '/^SERVER_ADDRESS/d' "$root/etc/railradius.env"
out=$(run)
called "systemctl restart railradius" || fail "not restarted after the unit changed"
grep -q 'lacks SERVER_ADDRESS' <<< "$out" || fail "no warning without SERVER_ADDRESS"

# A file that can't be installed stops the run: nothing is reported written, nothing restarted on the old file
echo '# old' > "$root/etc/caddy/Caddyfile"
stub install '[[ ${*: -1} != */etc/caddy/Caddyfile ]] || exit 1; exec '"'$(command -v install)'"' "$@"'
! out=$(run 2> /dev/null) || fail "went on after install failed"
! grep -q 'wrote /etc/caddy/Caddyfile' <<< "$out" || fail "reported the Caddyfile written although install failed"
! called "systemctl restart caddy" || fail "Caddy restarted on the old Caddyfile"
rm "$bin/install"

# SSH guard: no key or refused settings leave SSH as it is
rm "$root/etc/ssh/sshd_config.d/10-railradius.conf"
rm "$root/home/admin/.ssh/authorized_keys"
grep -q 'SSH left as it is' <<< "$(run)" || fail "no warning without a key"
[[ ! -f "$root/etc/ssh/sshd_config.d/10-railradius.conf" ]] || fail "password login off without a key"
echo 'ssh-ed25519 AAAA admin@laptop' > "$root/home/admin/.ssh/authorized_keys"
! SSHD_FAIL=1 run > /dev/null 2>&1 || fail "went on after sshd -t refused"
[[ ! -f "$root/etc/ssh/sshd_config.d/10-railradius.conf" ]] || fail "refused sshd settings left in place"

# Deploy access guard: a refused sudo rule is never written, and run as root nobody gets one
rm "$root/etc/sudoers.d/railradius-deploy"
! VISUDO_FAIL=1 run > /dev/null 2>&1 || fail "went on after visudo refused the deploy rule"
[[ ! -f "$root/etc/sudoers.d/railradius-deploy" ]] || fail "refused sudo rule written"
out=$(SUDO_USER=root run)
grep -q 'SSH left as it is' <<< "$out" || fail "no warning when run as root"
grep -q 'no deploy access' <<< "$out" || fail "no warning about deploy access when run as root"
[[ ! -f "$root/etc/sudoers.d/railradius-deploy" ]] || fail "sudo rule written for root"

# An update that failed is made up for by the next run, although Caddy's repository is in place then
rm "$root/etc/apt/sources.list.d/caddy-stable.list"
! UPDATE_FAIL=1 run > /dev/null 2>&1 || fail "went on after apt-get update failed"
run > /dev/null
called "apt-get update -q" || fail "no apt update after one that failed"

for bad in "" "rr.example.net; rm -rf /" "-x" ".rr.example.net"; do
  ! run "$bad" > /dev/null 2>&1 || fail "accepted the domain '$bad'"
done

echo "provision: all checks passed"
