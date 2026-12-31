#!/bin/sh
# Sets up the public server from the launch checklist (#157, docs/HOSTING.md): packages (JDK 25, Caddy, msmtp, ufw),
# the railradius system user and /opt/railradius, the env file template, the systemd unit and crash mail, the deploy
# swap script and its sudo rule, the weekly data refresh, journald retention, SSH by key only, the firewall and the
# Caddy site. Safe to run again: it rewrites only what differs from the files in deploy/, restarts only what it changed,
# and never touches /etc/railradius.env once it exists.
#
# Runs on the server only (Ubuntu 26.04, decisions.md), as root from a checkout or a copy of the repo:
#   sudo scripts/provision.sh railradius.example.org
# POSIX sh for the server; it is not meant to run in Git Bash on Windows (scripts/test/provision-test.sh checks it
# there with stand-ins).
#
# SSH lockout guard: password login is turned off only if the user who ran sudo has a key in authorized_keys, and
# the SSH rule is in the firewall before it is enabled. Keep the current session open and log in from a second one.
#
# PROVISION_ROOT prefixes every system path, for scripts/test/provision-test.sh.
set -eu

root=${PROVISION_ROOT:-}
repo=$(cd "$(dirname "$0")/.." && pwd)
deploy=$repo/deploy
app=/opt/railradius
caddy_keyring=/usr/share/keyrings/caddy-stable-archive-keyring.gpg
caddy_list=/etc/apt/sources.list.d/caddy-stable.list
deploy_swap=/usr/local/sbin/railradius-deploy-swap
deploy_state=/var/lib/railradius-deploy
refresh_command=/usr/local/sbin/railradius-refresh
refresh_config=/etc/railradius-refresh
refresh_state=/var/lib/railradius-refresh
connlimit_mark="# railradius: connection cap per IP"
# The value is a guess (HOSTING.md): it must leave room for many users behind one NAT. Per IPv4 address and per IPv6
# /64, the prefix one subscriber gets (GHSA-m28v-3g6m-6r3p)
connlimit_rule="-A ufw-before-input -p tcp --syn --dport 443 -m connlimit --connlimit-above 100 --connlimit-mask 32 -j REJECT --reject-with tcp-reset"
connlimit6_rule="-A ufw6-before-input -p tcp --syn --dport 443 -m connlimit --connlimit-above 100 --connlimit-mask 64 -j REJECT --reject-with tcp-reset"

say() { echo "provision: $*"; }
die() { echo "provision: $*" >&2; exit 1; }

# put <source> <target> <mode>: installs the file as root:root when its content differs; true if it did. A step that
# fails ends the run here: set -e is off in the callers' "put ... || true" and "if put ..."
put() {
    if [ -f "$root$2" ] && cmp -s "$1" "$root$2"; then
        return 1
    fi
    mkdir -p "$(dirname "$root$2")" && install -m "$3" "$1" "$root$2" && chown root:root "$root$2" \
        || die "could not install $2"
    say "wrote $2"
}

domain=${1:-}
case "$domain" in
    "" | *[!A-Za-z0-9.-]* | [.-]* | *[.-]) die "usage: sudo $0 <domain>, e.g. railradius.example.org" ;;
esac
[ "$(id -u)" = 0 ] || die "run as root (sudo)"
# shellcheck disable=SC1091
. "$root/etc/os-release"
[ "${ID:-}" = ubuntu ] || say "WARNING: written for Ubuntu 26.04, this is ${PRETTY_NAME:-unknown}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Packages. Caddy from its own repository: the maintenance page needs 2.8 or later (decisions.md).
if [ ! -f "$root$caddy_keyring" ]; then
    curl -1sSLf https://dl.cloudsmith.io/public/caddy/stable/gpg.key | gpg --dearmor -o "$root$caddy_keyring"
    say "added Caddy's signing key"
fi
curl -1sSLf https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt > "$work/caddy.list"
put "$work/caddy.list" "$caddy_list" 644 || true
# Every run: one that stopped right after writing the list left it in place, without its packages
apt-get update -q
# No questions, so the script runs unattended. msmtp's AppArmor profile can refuse the crash mail's msmtp -C on its
# temporary config file, so that profile stays off.
echo "msmtp msmtp/apparmor boolean false" | debconf-set-selections
# brotli: the app compresses the browser's timetable with it (#485), as Java can't. nano: the launch checklist edits /etc/railradius.env with it, and the minimal image has no editor of that kind
DEBIAN_FRONTEND=noninteractive apt-get install -y -q openjdk-25-jre-headless caddy msmtp ufw brotli nano

# User and files. data/ must be writable for the app (feed-alerts.json). The folder itself stays root's: systemd runs
# crash-mail.sh from it as root, and whoever owns a folder can replace the files in it. frontend/ is root's too: the app
# only reads it, and code run as its user must not be able to plant scripts every visitor runs (GHSA-x7ww-3jj4-m2gh).
if ! id railradius > /dev/null 2>&1; then
    useradd --system --home-dir "$app" --no-create-home --shell /usr/sbin/nologin railradius
    say "added user railradius"
fi
mkdir -p "$root$app/frontend" "$root$app/data"
chown root:root "$root$app"
chmod 755 "$root$app"
chown railradius:railradius "$root$app/data"
# A frontend/ from before was the app's user's, who may have planted links in it: -h changes them, never their targets
for served in "$root$app/frontend" "$root$app/frontend.prev"; do
    [ -e "$served" ] || continue
    chown -hR root:root "$served"
    chmod -R u=rwX,go=rX "$served"
done
put "$repo/scripts/crash-mail.sh" "$app/crash-mail.sh" 755 || true
put "$repo/scripts/send-mail.sh" "$app/send-mail.sh" 755 || true
# Before the two scripts that need it: the deploy swap and the data refresh
put "$repo/scripts/lib/work-lock.sh" "$app/lib/work-lock.sh" 644 || true

# Deploys from the dev machine (#182, scripts/deploy.sh): the swap script and its state outside the app's folder, whose
# data/ the app's user owns; uploads land in incoming/, the admin user's. That user may run the swap
# script, and only it, as root without a password.
put "$repo/scripts/deploy-swap.sh" "$deploy_swap" 755 || true
mkdir -p "$root$deploy_state"
chown root:root "$root$deploy_state"
chmod 755 "$root$deploy_state"
if [ "${SUDO_USER:-root}" = root ]; then
    say "WARNING: no deploy access set up: run this with sudo as the admin user"
else
    mkdir -p "$root$deploy_state/incoming"
    chown "$SUDO_USER:$SUDO_USER" "$root$deploy_state/incoming"
    chmod 700 "$root$deploy_state/incoming"
    allowed="$deploy_swap \"\", $deploy_swap rollback, $deploy_swap rollback-data, $refresh_command"
    echo "$SUDO_USER ALL=(root) NOPASSWD: $allowed" > "$work/sudoers"
    visudo -cqf "$work/sudoers" || die "visudo refused the deploy rule; nothing written"
    put "$work/sudoers" /etc/sudoers.d/railradius-deploy 440 || true
fi

# The weekly data refresh (scripts/server-refresh.sh), as a user of its own: feed zips are other people's files, and the
# feed list and its credentials stay hidden from the app's user. Its timer starts with the first feed list.
if ! id railradius-refresh > /dev/null 2>&1; then
    useradd --system --home-dir "$refresh_state" --no-create-home --shell /usr/sbin/nologin railradius-refresh
    say "added user railradius-refresh"
fi
mkdir -p "$root$refresh_state" "$root$refresh_config"
chown railradius-refresh:railradius-refresh "$root$refresh_state"
chown root:railradius-refresh "$root$refresh_config"
chmod 750 "$root$refresh_state" "$root$refresh_config"
put "$deploy/railradius-refresh.env" "$refresh_config/paths.env" 644 || true
put "$repo/scripts/data-refresh.sh" "$app/data-refresh.sh" 755 || true
put "$repo/scripts/server-refresh.sh" "$refresh_command" 755 || true
put "$deploy/railradius-refresh.service" /etc/systemd/system/railradius-refresh.service 644 || true
put "$deploy/railradius-refresh.timer" /etc/systemd/system/railradius-refresh.timer 644 || true

# Env file: the template once, never overwritten, so secrets filled in by hand stay
if [ ! -f "$root/etc/railradius.env" ]; then
    put "$deploy/railradius.env.example" /etc/railradius.env 600
fi
chown root:root "$root/etc/railradius.env"
chmod 600 "$root/etc/railradius.env"
grep -q '^SERVER_ADDRESS=127.0.0.1$' "$root/etc/railradius.env" \
    || say "WARNING: /etc/railradius.env lacks SERVER_ADDRESS=127.0.0.1; the forwarded-header trust depends on it"

# Service. Started only once the jar is uploaded; restarted when its unit changed.
unit_changed=false
sed "s/railradius\.example\.org/$domain/" "$deploy/railradius.service" > "$work/railradius.service"
put "$work/railradius.service" /etc/systemd/system/railradius.service 644 && unit_changed=true
systemctl daemon-reload
systemctl enable railradius
[ ! -f "$root$refresh_config/gtfs-feeds.txt" ] || systemctl enable --now railradius-refresh.timer
if [ -f "$root$app/railradius.jar" ]; then
    if $unit_changed; then systemctl restart railradius; else systemctl start railradius; fi
fi

if put "$deploy/journald.conf" /etc/systemd/journald.conf.d/railradius.conf 644; then
    systemctl restart systemd-journald
fi
# Ubuntu's rsyslog writes every entry a second time and rotates by its own rules, so journald's retention would not
# hold for it. Its socket too, which would start it again
if systemctl is-enabled --quiet rsyslog.service 2> /dev/null; then
    systemctl disable --now rsyslog.service syslog.socket
    say "stopped rsyslog. Its old files stay until you delete them: sudo bash -c 'rm -f /var/log/{syslog,auth.log,kern.log,ufw.log}*'"
fi

# SSH by key only, if the user who ran sudo can log in by key
sshd_dropin=/etc/ssh/sshd_config.d/10-railradius.conf
home=$(getent passwd "${SUDO_USER:-root}" | cut -d: -f6)
if [ "${SUDO_USER:-root}" = root ] || [ ! -s "$root$home/.ssh/authorized_keys" ]; then
    say "WARNING: SSH left as it is: run this with sudo as a user who logs in by key (~/.ssh/authorized_keys)"
elif put "$deploy/sshd.conf" "$sshd_dropin" 644; then
    if sshd -t; then
        # Ubuntu starts sshd per connection (ssh.socket), so new logins read the drop-in anyway
        systemctl try-reload-or-restart ssh
    else
        rm -f "$root$sshd_dropin"
        die "sshd -t refused the new settings; removed $sshd_dropin, SSH is unchanged"
    fi
fi

# Firewall: only SSH, 80 and 443 (HTTP/3 too); 8080 stays closed. The SSH rule goes in before ufw is enabled.
ufw default deny incoming
ufw default allow outgoing
ufw limit 22/tcp
ufw allow 80/tcp
ufw allow 443/tcp
ufw allow 443/udp
# <rules file under /etc/ufw> <rule>: the connection cap, once, before the file's first COMMIT, in place of one that the
# script wrote with another rule
add_connlimit() {
    if ! grep -qxF -- "$2" "$root/etc/ufw/$1"; then
        awk -v mark="$connlimit_mark" -v rule="$2" '$0 == mark { old = 1; next }
            old { old = 0; if (/connlimit-above/) next }
            !done && /^COMMIT$/ { print mark; print rule; done = 1 } { print }' "$root/etc/ufw/$1" > "$work/$1"
        put "$work/$1" "/etc/ufw/$1" 640
    fi
}
add_connlimit before.rules "$connlimit_rule"
add_connlimit before6.rules "$connlimit6_rule"
ufw --force enable
ufw reload

# Caddy site
sed "s/railradius\.example\.org/$domain/" "$deploy/Caddyfile" > "$work/Caddyfile"
caddy validate --config "$work/Caddyfile" --adapter caddyfile > /dev/null
# A restart, not a reload: the Caddyfile turns the admin API off, which caddy reload needs
if put "$work/Caddyfile" /etc/caddy/Caddyfile 644; then
    systemctl restart caddy
fi

say "done. Next (docs/HOSTING.md → Launch checklist):"
grep -q =CHANGE_ME "$root/etc/railradius.env" && say "  fill in every CHANGE_ME in /etc/railradius.env"
[ -f "$root$app/railradius.jar" ] || say "  upload jar, frontend/ and data/, then: sudo systemctl start railradius"
say "  from the dev machine: RAILRADIUS_URL=https://$domain scripts/probe.sh --public"
