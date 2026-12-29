# Hosting

How much server RailRadius needs, measured on the full data. Re-measure when the data or the search changes a lot.

## Plan

- The app only answers searches, from the binary cache `data/gtfs-store.bin` (171 MB, S20). A job of its own parses the GTFS zips on the server once a week ([Data refresh](#data-refresh)).
- Updating data: the weekly job builds a store, checks it and has the app restarted on it. The store is read only at startup, which takes ~3 s, so that is the downtime of an update. The log line `Binary cache read …` names the SHA-256 of the zips it was built from.
- The server needs the jar, `frontend/` and `data/gtfs-store.bin`. The app needs no zips; the refresh keeps them in a folder of its own (about 5 GB). Build the browser engine before copying `frontend/` (`mvn -f backend/pom.xml test`, then `scripts/engine.sh verify`), so `frontend/engine/` is there; without it every search runs on the server (#12).
- Rail tiles (#98): the server also needs the file `data/rail-tiles.pmtiles` (#173; without it the map keeps OpenFreeMap's rail, z8+ only). Build it by hand on the dev machine before a deploy, about every three months (OSM rail changes slowly), with `RAIL_TILES_WORK=E:/TMP/osm-rail scripts/rail-tiles.sh world` since the China feed (#104, #202: the planet, 96 GB, in the work dir; about 8 min for its rail and names copies (#416), then 1.7 min; after a new store only the lines without timetable are built, and `scripts/map-files.sh world` does this and the two files below, see [Map and name files](#map-and-name-files-416); `europe` builds Europe alone, under a minute with the rail-only copy up to date, 7 min from a fresh download: #141, #166; osmium-tool on the PATH: `docs/decisions.md`), and upload it with the deploy like `gtfs-store.bin`. The folder `data/rail-tiles/` of the loose tiles before #173 is no longer read: delete it on the server and the dev machine (and `data/rail-tiles-parts/` on the dev machine). Keep the extract in the work dir for the next build. Disk: see [Rail tiles](#rail-tiles-93-2026-11-27).
- Track network (#112): the server also needs `data/rail-tracks.bin` (154 MB since #202 with China, 215 MB since #244 with Japan, Southeast Asia, North America, Oceania and the boxes of the tier 5 countries; without it journeys are drawn as straight lines between the stops). Build it from the same extract right after the rail tiles, so the lines sit on the drawn track: `RAIL_TILES_WORK=E:/TMP/osm-rail scripts/rail-tracks.sh world` (Europe's extract and the regions of `scripts/track-regions.txt` from the planet's rail-only copy, about 15 s, `-Xmx3g`, #416; `europe` alone 12 s since #142 from the rail-only extract the tile build wrote, 7.4 min from the full one). It replaces the dev area's file in `backend/data/`, so build the dev one again afterwards (`scripts/rail-tracks.sh`, 11 s plus packaging the backend) if you keep developing on dev data. Upload it with the deploy like `gtfs-store.bin`; the app reads it at start (~1 s), and logs an error and draws straight lines if its format is older than the jar's. See [Track network](#track-network-110-2026-11-28).
- Set `RAILRADIUS_ADMIN_TOKEN` to a long random value (e.g. 32+ random bytes in hex): the feed alerts (F29) are turned on and paused in the admin panel, which needs it. Through the SSH tunnel (a loopback address) it also exempts its holder from the search rate limit, never from the public host (GHSA-qqhq-h84w-vh5w), and it opens the whole admin API (reload, cache delete, feed download) to them, so keep it secret. Unset, `/api/admin/**` answers 403. The proxy keeps the admin API off the internet anyway: see [Admin surface](#admin-surface-s35).
- Feed alert mail (F29): set `SPRING_MAIL_HOST`, `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD` and `RAILRADIUS_ALERTS_TO` (for Gmail: `smtp.gmail.com` and an app password), then open the admin panel → Alerts, send a test email and turn alerts on. They stay off until then, so a server that isn't live yet sends nothing. On/off and the pauses are kept in `data/feed-alerts.json`, so `data/` must be writable. The alerts read how long each feed runs from `gtfs-store.bin`, not from zips; a store written before format version 2 is not read at all, so build it again from the zips before deploying this version.
- The search rate limit (F26) is per client IP. Behind a reverse proxy (nginx, Caddy, Cloudflare) set `RAILRADIUS_FORWARD_HEADERS_STRATEGY=native`, or every visitor shares the proxy's budget. Without one, leave it unset: clients could otherwise fake their IP with `X-Forwarded-For`.
- Without zips, the feed update center logs all feeds as missing at startup and once a day. That is expected.

## Admin surface (S35)

The admin API and the actuator stay off the public internet. The proxy refuses them, and the admin uses the panel through an SSH tunnel. The admin token (B45: server-side session cookie, token in page memory only) and the failed-login throttle (B46: 5 failures per client in 15 min, then 429) stay as defence in depth.

- The proxy is Caddy (automatic TLS, short config); its site block is [`deploy/Caddyfile`](../deploy/Caddyfile), installed by `scripts/provision.sh`. nginx would need the same three rules.
- The proxy refuses `/api/admin` and `/actuator` with everything below them, except `/actuator/health`. `/api/health` stays open for the uptime check.
- `/actuator/metrics` (#314) has no token check of its own, so this proxy rule is all that keeps it off the internet. It holds only totals (searches, refusals, cache, warmer, feed downloads, JVM; list in `docs/architecture/api.md` → Actuator), no IP addresses or other per-visitor data. Read it through the tunnel: `RAILRADIUS_URL=http://localhost:8080 scripts/api.sh metrics railradius.search`. The counts start at zero with each start of the app.
- Match on the normalized path, not the raw one, or `/api//admin/…`, `/api/x/../admin/…`, `/api/%61dmin/…` or `/API/admin/…` slip past. Caddy's `path` matcher cleans dot segments and double slashes, decodes escapes and ignores case. The app uses no `;` path parameters, but Tomcat strips them (`/api;x/admin/…` reaches `/api/admin/…`), so the proxy refuses any path with `;`.
- The proxy caps request bodies at 64 KB (`request_body`), and the app at 16 KB itself: a JSON body of any size would otherwise be read into the heap, and enough of them at once crash the JVM.
- The app answers only its own domain and the loopback names (`HostCheckFilter`, `RAILRADIUS_ALLOWED_HOSTS` in the unit, written by `scripts/provision.sh`), any other `Host` gets 421: a page that rebinds its name to 127.0.0.1 can't use the admin's open tunnel (GHSA-rfx9-3m5v-q8pp). Change the domain by rerunning `provision.sh`, or the app turns the new one away.
- The app port must not be reachable directly: keep 8080 closed in the firewall ([Launch checklist](#launch-checklist-s38)), and bind the app to loopback with `SERVER_ADDRESS=127.0.0.1`.

After each proxy change, every one of these must get 404 or 400 from the public host, and `/api/health` 200: `/api/admin/debug/status`, `/api//admin/debug/status`, `/api/x/../admin/debug/status`, `/api/%61dmin/debug/status`, `/api%2Fadmin/debug/status`, `/API/admin/debug/status`, `/api;x/admin/debug/status`, `/actuator/env`, `/actuator/metrics`. Use `curl --path-as-is` so curl sends the dots and slashes unchanged. `scripts/probe.sh --public` runs all of them and more.

Admin panel through the tunnel: `ssh -L 8080:localhost:8080 user@server`, then open `http://localhost:8080/`. The "Dev login" at the bottom left of the map is shown only when the page is opened from a loopback host (`localhost`, `127.0.0.1`, `[::1]`), so the public site has no login form. Log in with `RAILRADIUS_ADMIN_TOKEN`. If 8080 is taken locally, use another local port (`-L 8090:localhost:8080`, then `http://localhost:8090/`).

## Launch checklist (S38)

In order, before the site goes public, on the chosen server (Ubuntu 26.04, [Size](#size)). Items marked *verify* are not tested on a real server yet.

**Set up the server (#157)**
- [ ] Log in by SSH key as a non-root user with sudo (netcup's image: add the key, create the user), copy the repo there (a `git clone` is enough; the script needs `deploy/` and `scripts/`), then run:
  ```
  sudo scripts/provision.sh <domain>
  ```
  Keep that session open and check a second login works before closing it. The script can be run again any time (after a change to `deploy/`, or to check a server): it rewrites only the files that differ, restarts only what it changed, and leaves a filled-in `/etc/railradius.env` alone. Checked locally with stand-ins by `scripts/test/provision-test.sh`, and on the server (2026-11-29): a run with nothing changed in `deploy/` or `scripts/` prints no `wrote` line. What it does:
  - Packages: `openjdk-25-jre-headless`, `msmtp`, `ufw`, `nano` (the minimal image has none, and the next step uses it), and `caddy` from Caddy's own apt repository (Ubuntu's is older than the 2.8 the maintenance page needs).
    Installed without questions; msmtp's AppArmor profile stays off, since it can refuse the crash mail's `msmtp -C` on a temporary config file.
  - User `railradius`, and `/opt/railradius/` owned by root with only `data/` owned by `railradius`; `data/` must be writable (`feed-alerts.json`, see [Plan](#plan)). The folder itself stays root's, as systemd runs `crash-mail.sh` from it as root. `frontend/` (and a `frontend.prev/`) is made root's, readable by all: the app only reads it, and its user must not be able to plant scripts every visitor runs (GHSA-x7ww-3jj4-m2gh).
  - `/etc/railradius.env` from [`deploy/railradius.env.example`](../deploy/railradius.env.example), once, `root:root` mode `600` (systemd reads it as root before switching user). Warns if `SERVER_ADDRESS=127.0.0.1` is missing.
  - The unit [`deploy/railradius.service`](../deploy/railradius.service) and the crash mail `/opt/railradius/crash-mail.sh` (from `scripts/`, `root:root` mode `755`), enabled; started only once the jar is there. The unit sandboxes the app (GHSA-x7ww-3jj4-m2gh): the system read-only except `data/` (`ProtectSystem=strict`, `ReadWritePaths`), no home folders, its own `/tmp`, no devices, kernel settings or set-uid; not `MemoryDenyWriteExecute`, which the JIT cannot run under. `crash-mail.sh` runs outside it (`ExecStopPost=+`). *Verify*: `systemd-analyze security railradius` and `systemctl show railradius -p ProtectSystem -p NoNewPrivileges`.
  - journald keeps the log at most 14 days ([`deploy/journald.conf`](../deploy/journald.conf)), and alone: rsyslog, which Ubuntu installs beside it, is turned off.
  - SSH by key only ([`deploy/sshd.conf`](../deploy/sshd.conf) as `/etc/ssh/sshd_config.d/10-railradius.conf`): only if the user who ran sudo has a key in `~/.ssh/authorized_keys`, and removed again if `sshd -t` refuses it.
  - Firewall open only for SSH (`ufw limit`: an IP is refused after 6 connections in 30 s), 80 and 443 (TCP, and UDP for HTTP/3); 8080 stays closed. The SSH rule goes in before ufw is enabled. Plus the connection cap below.
  - [`deploy/Caddyfile`](../deploy/Caddyfile) as `/etc/caddy/Caddyfile` with the domain filled in, checked with `caddy validate` first. It turns Caddy's admin API off (`admin off`): on `127.0.0.1:2019` it takes a new config from any local process without a password (GHSA-x7ww-3jj4-m2gh). So `systemctl reload caddy` fails; the script restarts Caddy after a change instead (a second without the site). *Verify*: `ss -tln` lists nothing on 2019.
- [ ] Fill in every `CHANGE_ME` in `/etc/railradius.env` (`sudo nano /etc/railradius.env`; the admin token from `openssl rand -hex 32`). The other values are fixed: `native` forwarded headers are right only because Caddy is in front and replaces any `X-Forwarded-For` the client sends (it trusts incoming forwarded headers only from its `trusted_proxies`, none by default). Tomcat trusts the header only from loopback and private addresses, so Caddy must reach the app on `127.0.0.1`. The frontend path is needed because its default (`../frontend/`) is relative to `backend/` in the repo.
- [ ] Deploy the jar, `frontend/` and the data (`gtfs-store.bin`, `rail-tracks.bin`, `rail-tiles.pmtiles`, `untimed-lines.json`, `station-names.json`, each with its build info) from the dev machine with `scripts/deploy.sh all` ([Deploying](#deploying-182)). By hand instead: upload them to `/opt/railradius/`, `sudo chown -R railradius:railradius /opt/railradius/data`, `sudo chown -R root:root /opt/railradius/frontend`, then `sudo systemctl start railradius`.

**App: how the unit and crash mail behave**
- Crash mail (#159): the unit runs `crash-mail.sh` as root after every stop; after an unclean one it mails `RAILRADIUS_ALERTS_TO` the reason and the last 50 journal lines (IP addresses replaced by `[IP removed]`, since failed admin logins log them: privacy notice, #4), with the `SPRING_MAIL_*` login from `/etc/railradius.env` (optional `SPRING_MAIL_PORT`, default 587). At most one mail per 30 min (stamp in `/var/lib/railradius-crash-mail/`). Snooze while it is down and cannot be fixed yet: `sudo /opt/railradius/crash-mail.sh snooze 18:00` (or `"tomorrow 08:00"`, `"+6 hours"`; a time already past today means tomorrow), `... unsnooze`, `... status`; the mail says so too. Local check of the script with stand-ins: `scripts/test/crash-mail-test.sh`.
- `-XX:+ExitOnOutOfMemoryError`: at `-Xmx1280m` and 2 permits no search ran out of memory (S25; since 2026-12-13 the unit runs `-Xmx2g`, see Size), so an OutOfMemoryError means something unexpected; the JVM exits and systemd starts it again (~3 s from the store) instead of running on in an unknown state. Running streams are lost then. Logs: `journalctl -u railradius`. systemd never gives up restarting it (`StartLimitIntervalSec=0`); after repeated crashes it waits longer each time, from 5 s up to 2 min (`RestartSteps`, `RestartMaxDelaySec`).
- [ ] **Not yet tested on a server (#159):** check the crash mail once the server is up. `sudo systemctl kill -s KILL railradius` → one mail with `signal` and the log tail; a second kill within 30 min → no mail (`journalctl -u railradius | grep crash-mail` says it was throttled); `sudo systemctl restart railradius` → no mail; `snooze "+10 min"` then a kill → no mail, `unsnooze` then a kill after 30 min → mail. Also confirm that systemd sets `SERVICE_RESULT` in `ExecStopPost` (systemd ≥ 232) and that msmtp accepts the Gmail app password. Then close #159.

**Proxy (Caddy)**
- HSTS: the site block sets `Strict-Transport-Security "max-age=31536000"`. The app sets the other security headers itself (B47) but not HSTS, since it doesn't know it is behind TLS. Caddy gets the certificate and redirects HTTP to HTTPS on its own. Add `includeSubDomains` only if every subdomain of the domain serves HTTPS.
- [ ] Maintenance page while the app restarts (#3). The app serves the page itself, so during a restart (~3 s, ~8 s after a crash with `RestartSec=5`) a new visitor would get only Caddy's empty 502; the site block's `handle_errors 502` serves `frontend/maintenance.html` instead. It stands alone (no file of the app is reachable then) and reloads itself every 5 s, so the visitor lands on the map once the app is back. `/api/*` keeps the bare 502: an open page reads it as "updating timetables" (F28), and HTML there would only confuse its callers. Status 503, not 200, so crawlers and the uptime check don't take it for the site. A reload from the zips needs nothing here, since the app keeps serving the page during it. *Verify*: with the app stopped, `curl -i https://<host>/` must answer 503 with the page and `curl -i https://<host>/api/health` 502.
- [ ] SSE not buffered: Caddy's `reverse_proxy` flushes `text/event-stream` responses immediately, so no `flush_interval` is needed. *Verify*: `curl -N "https://<host>/api/reachability/stations?…"` must print each round's event as it comes, not all at the end.
- [ ] No proxy timeout below 6 min on a stream. Longest legitimate stream: ~2 min (90 s queued behind a full queue + a 30 s search, S36); the app ends any stream after 5 min (`STREAM_TIMEOUT`). The proxy must not end one first, so if a timeout is set anywhere (`timeouts { write }` in the global `servers` options, `read_timeout`/`write_timeout` in `transport http`, `stream_timeout`), use `6m` or more. Caddy sets none of these by default (*verify* against the installed version's docs). The longest gap between two events is under ~30 s (the `:queued` comment every second while queued, then a round's stations at least every deadline), so an idle-read timeout like nginx's `proxy_read_timeout` would need only > 30 s, but a total time limit needs > 5 min. With nginx instead: `proxy_buffering off; proxy_read_timeout 360s;`.
- [ ] Connection caps. What already limits load: the search rate limit per IP (F26), the search gate (2 running, 6 queued, then 503), the 30 s deadline and the 5-min stream timeout. Caddy has no per-IP connection or request limit of its own; a request rate limit needs a custom build with the `caddy-ratelimit` plugin (`xcaddy`), which the app's own limit makes unnecessary for now. The script caps open connections per IP in the firewall, in `/etc/ufw/before.rules` before `COMMIT` (*verify*; the value is a guess and must leave room for many users behind one NAT):
  `-A ufw-before-input -p tcp --syn --dport 443 -m connlimit --connlimit-above 100 --connlimit-mask 32 -j REJECT --reject-with tcp-reset`
  and the same per IPv6 /64 in `/etc/ufw/before6.rules` (chain `ufw6-before-input`, `--connlimit-mask 64`, GHSA-m28v-3g6m-6r3p). Neither covers HTTP/3 over UDP.
- Log retention, to state in the privacy notice (F45): the app logs to stdout, so journald keeps it, at most 14 days (`MaxRetentionSec=13d` and `MaxFileSec=1day`, set by the script: journald deletes whole files only, and only when it starts a new one, so an entry can live up to a day longer than the first setting says). *Verify*: `systemctl is-active rsyslog syslog.socket` says `inactive` twice and `ls /var/log/syslog*` finds nothing. rsyslog would keep a second copy that these settings don't reach; the script turns it off and prints the command that deletes its old files. Caddy writes no access log unless the site block has a `log` directive; the global `log` block keeps requests and visitors' addresses out of its other entries.

**After each deploy**
- [ ] The abuse probe against the public host: `RAILRADIUS_URL=https://<host> scripts/probe.sh --public` (Git Bash or Linux). It covers the path tests from [Admin surface](#admin-surface-s35), invalid and oversized parameters, unknown stations and the security headers including HSTS, prints PASS/FAIL per request and must end with `0 failed`. Without `--public` it checks the app itself on `localhost:8080`; with an admin token configured, that run blocks admin logins from the server's own address for 15 min (the failed-login throttle).
- [ ] External uptime check (any free monitor, e.g. every 5 min, alert by mail) on `https://<host>/api/health`. It answers 503 while no data is loaded (startup without data, failed load), so the status code alone is enough (#2).

**Each update of the store or jar**
- [ ] Each data file comes with its build info (#156): `gtfs-store.bin.build.json`, `rail-tracks.bin.build.json`, `rail-tiles.pmtiles.build.json`, `untimed-lines.json.build.json` and `station-names.json.build.json` next to the file. It says when the file was built and from which inputs (zips, OSM extracts), and the hash of those inputs that the file's own header holds. Build the store with a Java whose time zone data is as new as the server's: the app WARNs at start if the two differ ("built with time zone data"), and then a country that changed its clocks in between shows wrong times (Morocco an hour early with 2026b and 2026f). Upload a data file and its build info together, and move them together below.
- [ ] Keep the previous ones for rollback. `scripts/deploy.sh` does this ([Deploying](#deploying-182)); by hand: upload as `*.new`, then `mv data/gtfs-store.bin data/gtfs-store.bin.prev` (likewise its `.build.json`), `mv railradius.jar railradius.jar.prev` and move the new files in place, then `sudo systemctl restart railradius`. Roll back by moving the `.prev` files back and restarting. Roll back jar and store together: a jar does not read a store of another format version.
- [ ] *Verify* after the restart: `journalctl -u railradius -n 200 --no-pager | grep -E "built|build info|format version"` shows one `… built <date> from <inputs>` line per file. A WARN `is of another build` means a data file was moved without its build info; `has format version` means the jar and a file don't match (roll back both). To check that an upload arrived intact, compare `sha256sum data/gtfs-store.bin data/rail-tracks.bin` on the server with the dev machine's.
- [ ] The off-site copy of the last good data set is the dev machine's: after a deploy that passed the checks above, copy the deployed `gtfs-store.bin`, `rail-tracks.bin`, `rail-tiles.pmtiles`, `untimed-lines.json`, `station-names.json` and their build info to `backend/data/deployed/` there. The store can only be rebuilt from feed zips that change upstream, so this copy (and the server's `.prev`) is the only way back to a store as it was.

**Server backup (#209)**
- A netcup snapshot of the whole disk is the quick way back to a working server, `/etc/railradius.env` with its secrets included. The VPS boots by UEFI, so netcup offers only offline snapshots, and only by hand: SCP → Media → Snapshots, disk `vda`, type Offline Snapshot. Shut the server down cleanly first (SCP → Control → Shutdown, or `ssh -t railradius "sudo systemctl poweroff"`), create the snapshot, then start it again; the app needs about a minute to answer `/api/health` with 200. The first one, `launch-2026-12-09`, was taken after the domain went live and the audit passed. Take a new one after a change to the server itself (a `provision.sh` run that wrote something, new secrets), not after a deploy: the deployed files have their `.prev` copies and the dev machine's copy above.
- Without a snapshot: a fresh image, `provision.sh`, new secrets in `/etc/railradius.env`, then copy the files from `backend/data/deployed/` into `backend/data/` and run `scripts/deploy.sh all`.

## Deploying (#182)

One command on the dev machine, from the repo root: `scripts/deploy.sh jar`, `frontend`, `data`, `store` or `all` (several may be named). It reaches the server as the SSH host `railradius` (an alias in `~/.ssh/config`; set `RAILRADIUS_DEPLOY_HOST` for another).
- **What it builds:** first the search engine for the build machine (`scripts/engine.sh build`, cargo with the `wasm32-wasip1-threads` target), whose library the backend's tests search with; `jar` with the backend's tests (`clean package`), plus the search engine's Linux library (#273), `librailradius_engine.so`, which it downloads with `gh` from the passed `tests` run of the released commit (the artifact `engine-linux-x86_64`, kept 90 days; for an older commit, run the workflow on `main` again), so the server needs no Rust. The swap script installs it next to the jar, where the unit's `RAILRADIUS_ENGINE_DIR` points; a server whose swap script or unit predates it refuses the upload, or the new jar does not start without the library and the swap script rolls back, so rerun `provision.sh` first (step 4 of [Releasing](#releasing)); `frontend` as tracked in git (without `frontend/test/`) plus the browser engine built then, checked against the backend's tests (`scripts/engine.sh check`); `data` takes `rail-tracks.bin`, `rail-tiles.pmtiles`, `untimed-lines.json` and `station-names.json` with their build info from `backend/data/` as they are; `store` takes `gtfs-store.bin`, which a release needs only when its jar reads another format, as the server builds a newer one every week ([Data refresh](#data-refresh)). It refuses rail tiles, a track network or station names whose build info names no Europe or planet input, since the dev area's files have the same names. Code (`jar`, `frontend`) it deploys only from a clean checkout of `origin/main`, the released state ([Releasing](#releasing)): it fetches `origin/main` and refuses when `HEAD` is another commit or the code has uncommitted changes, and checks again before the upload, as another session may switch a shared checkout's branch during the build. Data comes from `backend/data/` without that check.
- **On the server:** it uploads into `/var/lib/railradius-deploy/incoming/` (the admin user's) with a `SHA256SUMS`, then runs `sudo railradius-deploy-swap` (`scripts/deploy-swap.sh`, installed by `provision.sh`). That copies the upload into its own root-only folder without following links, checks the names (only the files above), the checksums and that `frontend.tar` holds no links, keeps each replaced file as `.prev`, dates the page's files to that moment (below), restarts the service and waits up to 60 s for `/api/health`. If the app does not come up healthy, it puts the `.prev` files back and restarts again.
- **What differs from the server:** `scripts/deploy.sh status` deploys nothing. For each data file it says `same` or `DIFFERS`, with the build date and checksum here and on the server and the inputs only one side has (an extract, a feed zip), or `missing`. The served countries and the map's rail lines come from these files, not from the code, so comparing `dev` with `main` alone misses them: on 2026-12-10 the server's rail tiles were built from `europe.rail.osm.pbf`, the dev machine's from `planet.rail.osm.pbf`, while the code compared equal there. It reads the server over one SSH connection.
- **Undo the last deploy:** `ssh railradius sudo railradius-deploy-swap rollback`. It restores what the last deploy replaced, nothing else. Data deployed alone, by the refresh or by `deploy.sh data` or `store`, has its own way back, `railradius-deploy-swap rollback-data`, up to three deploys deep: the replaced files are in dated folders under `/var/lib/railradius-deploy/data-releases/`, so a data deploy doesn't use up the way back from a code release. A code deploy that brings a store empties them. `rollback` can be run again if it was cut off; deploy jar and store together when the store's format changed. A restored page gets the date of the rollback: a browser asks whether a file is newer than its copy, so with the old dates every visitor of the newer page would keep its scripts, and they stop at the first module the restored page lacks. Restoring a page by hand (`mv`) needs `sudo find /opt/railradius/frontend -type f -exec touch {} +` after it, and so does a rollback by a swap script from before 2026-12-24.
- **Sudo:** `provision.sh` lets the admin user (the one who ran it with sudo) run exactly `railradius-deploy-swap`, its `rollback` and `rollback-data`, and `railradius-refresh` as root without a password (`/etc/sudoers.d/railradius-deploy`, checked with `visudo`), and nothing else. The swap script and its state live outside `/opt/railradius/`, whose `data/` the app's user owns. It installs `frontend/` as root's.
- Tests with stand-ins: `scripts/test/deploy-test.sh` (dev side) and `scripts/test/deploy-swap-test.sh` (server side; its link checks run only on Linux, where `ln -s` makes real links).

## Data refresh
The server downloads the timetables and builds the store itself, every Tuesday at 02:30 (`railradius-refresh.timer`), as the user `railradius-refresh`. `scripts/data-refresh.sh` does the work, `scripts/server-refresh.sh` (on the server: `railradius-refresh`) mails the report after each run and deploys. The mail goes to `RAILRADIUS_ALERTS_TO` with the login of the crash mail. **A week without any mail means that the refresh has stopped.**

| Mail | What to do |
|---|---|
| new data ready, waiting for you | read the report, then `ssh railradius sudo railradius-refresh deploy` |
| new data is live | nothing. Undo: `ssh railradius sudo railradius-deploy-swap rollback-data`, up to three times |
| HELD | the new store lost too much: the report's first section says what. If that is right, `release`, then `deploy`. If one feed is to blame, `back <feed>`, then `run` |
| nothing new | nothing; the report names feeds that were refused or not downloaded |
| FAILED, NOT deployed | the mail holds the end of the log; the data from before is served. `run` starts it again |
| THE SITE IS DOWN | the undo failed too: `journalctl -u railradius`, then `ssh railradius sudo railradius-deploy-swap rollback-data` |

- **Undone data stays undone:** `rollback-data` also turns automatic deploys off, as the next run would build the same data again. Put the feed to blame on hold or `back`, then `auto on`.
- **By hand:** `ssh railradius sudo railradius-refresh <command>` with `run`, `status`, `report`, `deploy`, `release`, `accept <feed>`, `back <feed>`, `auto on` or `auto off`. Until `auto on`, a run never deploys by itself.
- **A trip the search can't take** (more than 127 stops, or longer than 5 days 16 h) is left out of the store and listed in the report; nothing is to be done unless the train is wanted. If the store as a whole is too much for the search (65,536 different sets of running days, or 2^20 trips), the build fails with "The search can't take the new store" in the log, and the served data stays: leave out a feed, or raise the limit in the engine. The full data of 2026-12-25 has 33,529 sets of days, half the limit, and about 452,000 of the trips.
- **A refused feed** keeps its zip and blocks no other. The report says why and for how long. If the refusal is wrong: `accept <feed>`, then `run`.
- **Feed list and holds:** the server has a copy of its own. After a change to `backend/config/gtfs-feeds.txt`: `ssh railradius sudo railradius-refresh feeds < backend/config/gtfs-feeds.txt`. Credentials of feeds are in `/etc/railradius-refresh/application.yml` (`root:railradius-refresh`, mode 640), as in `backend/config/application.yml`.
- **Feeds without a download URL** and converted ones (Vietnam): `ssh railradius sudo railradius-refresh zip vietnam < backend/data/gtfs/gtfs_vietnam.zip`.
- **A release that changes the store's format** needs a store from the dev machine once (`deploy.sh jar frontend store`), as the server builds with the jar it serves. Afterwards `run`, as that store may be older than the one it replaced. The swap script refuses a refreshed store from before the jar. Any other release leaves `store` out.
- **Not rebuilt:** rail tiles, track network, `untimed-lines.json` and `station-names.json` still come from the dev machine (they need about 8 GB of memory and the planet's extract).
- **What it can't see:** 15 % fewer trains in a feed pass, and so does a new zip with an old timetable that looks healthy (Lithuania, December 2026). Such a feed needs a hold.
- **Limits:** the unit gets the processor time that searches leave, at most 2 of 4 cores, and 4 GB. When memory runs out, the refresh is stopped, not the app.
- **Measured** on 2026-12-24 with the unit and its limits in WSL2 (Ubuntu 26.04, Java 25.0.5.1, 4 processors, the app serving the full data beside it), 99 zips, dev machine busy with other work, one run each: 28 min with downloads of all feeds, 15 min when nearly all answered "not modified"; at most 3.3 GB of memory of its own; deploy 19 s and undo 13 s until the app was healthy again. Median of 20 fresh searches with 3 changes: 183 to 186 ms right after, 213 to 443 ms during a run; with 1 change 19 to 20 ms and 21 to 49 ms. Not measured on the live server.
- **What it caught on that day:** fresh German and Dutch zips with as many trains as before, in which trains across the border had lost their foreign or their German half. Each passed on its own; the comparison of the stores held them, as Zürich reached 13,324 stations with 2 changes instead of 17,245.

The comparison doesn't notice when trains that a feed cuts in parts are no longer joined: a feed that drops its in-seat transfers or train numbers keeps its trains, which then need a change. Such a feed has more trains than before in the report; `scripts/known-trains.sh <new> <served>` says which of the direct trains in `docs/known-trains.txt` are gone.

## Releasing

`dev` (the default branch) collects finished work, each piece through a pull request with a green `test` check; `main` is what runs on the server. Claude Code follows these steps through the `/release` skill (`.claude/skills/release/`): change both together. A release takes several features at once:
1. Compare both halves of what runs: the code (`git log origin/main..origin/dev`) and the data (`scripts/deploy.sh status`). Decide whether the data goes along; a data file that differs only because it was rebuilt locally is not part of the release unless you deploy it.
2. Before it, try `dev` locally once (`/run-dev`, or full data when the store or search changed).
3. Open a pull request from `dev` into `main` and merge it, once `test` is green, with a merge commit, never squashed: a squash leaves `dev` with commits `main` lacks, and the next release conflicts.
4. When the release changes the server itself (`deploy/`, `scripts/provision.sh`, `deploy-swap.sh`), first take a snapshot ([Server backup](#launch-checklist-s38)) and rerun `provision.sh` on the server, since `deploy.sh` brings none of these files: in the server's checkout, `git fetch origin && git checkout --detach origin/main`, then `sudo scripts/provision.sh <domain>`. It prints a `wrote` line for each file it changed. Otherwise the deploy's `.prev` copies are the way back.
5. Deploy from a detached worktree of `origin/main`, not from a checkout other sessions share: `git fetch origin && git worktree add --detach ../rr-release origin/main`, run `scripts/deploy.sh` there (`jar`, `frontend` or `all`; for `data` it needs the files in its own `backend/data/`), then `git worktree remove ../rr-release`.
6. Run the abuse probe against the public host ([Launch checklist](#launch-checklist-s38), After each deploy).

An urgent fix: branch from `main`, pull request into `main`, deploy as above, then merge `main` into `dev` (a pull request into `dev`).

### Quarterly upstream dependency check

Review these manually each quarter, before deciding whether to test an update. A newer release is not, by itself, evidence that the version in use is unsupported or end-of-life.

Checked **2026-12-18**:

| Project | Version in use | Latest available | Support / EOL |
|---|---:|---:|---|
| [Spring Boot](https://spring.io/projects/spring-boot#support) | 4.0.10 | 4.2.1; 4.0.11 is also available | Spring promises at least 12 months of support per minor version; use its supported-version list for current status, not the newest version number. |
| [Rust](https://releases.rs/) (browser engine, #273) | 1.100.1 on the dev machine; CI uses its runner's stable | not checked yet (added 2026-12-19) | A new stable every 6 weeks; only the latest stable gets fixes. The engine uses no crates, so an update changes only the compiler. |
| [MapLibre GL JS](https://github.com/maplibre/maplibre-gl-js/releases) | 6.11.2 | 6.22.0 | No published support or EOL schedule found. |
| [Planetiler](https://github.com/onthegomap/planetiler/releases) | 0.10.2 | 0.11.2 | No published support or EOL schedule found. |
| [osmium-tool](https://github.com/osmcode/osmium-tool/releases) | 1.19.1 | 1.19.1 | No published support or EOL schedule found. |

`dependabot.yml` schedules monthly version updates for GitHub Actions only; Maven updates remain intentionally off (`docs/decisions.md`). Dependabot vulnerability alerts are enabled for the repository, but automatic security update pull requests are disabled. Those security alerts are separate from this manual version-update policy and do not update the listed pins.

## Fixing it from the phone

Everything here works over plain SSH, so a phone SSH app is enough (Termius, Blink Shell on iOS, JuiceSSH on Android). Give the phone its own key, made in the app, and add its public key to `~/.ssh/authorized_keys` on the server: losing the phone then means removing that one line. Mobile data reconnects a lot, and `ufw limit` refuses an IP after 6 SSH connections in 30 s, so wait half a minute if a login is refused.

In this order:

1. Stop the crash mails while you look (they start again on their own):
   ```
   sudo /opt/railradius/crash-mail.sh snooze "+6 hours"
   ```
2. What state is it in, and why did it stop:
   ```
   systemctl status railradius
   journalctl -u railradius -n 100 --no-pager
   ```
3. Start it again:
   ```
   sudo systemctl restart railradius
   ```
4. It keeps crashing: systemd keeps restarting it, waiting up to 2 min between tries. Read why in the log, and snooze the crash mail meanwhile (above). A unit installed before 2026-12-04 still stops after 5 crashes in 10 min (`status` says `start-limit-hit`): `sudo systemctl reset-failed railradius && sudo systemctl start railradius`, then rerun `provision.sh`.
5. It broke after an update: undo the last deploy, all its parts together ([Deploying](#deploying-182)):
   ```
   sudo railradius-deploy-swap rollback
   ```
6. Check it serves again (200 once the data is loaded, ~3 s after the start):
   ```
   curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/api/health
   ```
7. Mails back on early once it is fixed: `sudo /opt/railradius/crash-mail.sh unsnooze`

Rebuilding the store or the jar needs the dev machine; from the phone only roll back or restart. The admin panel works through a port forward in the app (local 8080 to `localhost:8080`, then `http://localhost:8080/` in the phone's browser), but phones tend to drop the tunnel when you switch apps, and the panel is not laid out for a phone screen.

## Size

- **4 vCores and 8 GB RAM, run with `-Xmx2g -XX:+UseCompactObjectHeaders`** and the default gate (2 searches at once, 6 queued). Measured at `-Xmx1280m` in S25 below, where the process peaked at ~1.5 GB working set. Raised to `-Xmx2g` on 2026-12-13 (#244): with #267's engine and Japan the heap sat close to 1280m (see the Japan measurements), and the world feeds still to come need room. 8 GB still leaves plenty for the OS.
- RAM: 4 GB would fit too. Below `-Xmx1g` it gets tight: `-Xmx768m` still answers everything but with constant full GCs, and at `-Xmx640m` searches fail with the `error` event.
- CPU: since #341 a search in the Rust engine spreads its large rounds over all processors the JVM sees, as the Java search did, so the 2 permits share the 4 vCores and one search alone uses them all. Shared vCores are slower than the dev machine's cores, so judge S24's targets on the server. Measured there on 2026-12-22: 5 transfers p50 0.9 s, p95 1.3 s ([On the live server](#on-the-live-server-351-2026-12-22)).
- More permits don't help: 4 permits need ~1.5 GB heap and a burst of 8 large searches finished no sooner.
- **Chosen (2026-11-29): netcup VPS Lite 2 G12.5s with Ubuntu 26.04 LTS** (4 vCores, 8 GB, 160 GB SSD; €9.50/month incl. VAT, 3-month term, price as of 2026-10-13). Reasons in `docs/decisions.md`. Budget option: VPS Lite 1 G12.5s (2 vCores, 4 GB, 80 GB, €5.86/month, 6-month term), with ~1.5× slower searches. Before S25 the candidate was VPS Lite 3 (8 vCores, 16 GB, €16.66/month) for the legacy engine's `-Xmx9g`.

## Benchmark commands

`scripts/bench.sh` (run from the repo root, in Git Bash on Windows; `scripts/bench.sh help` lists its commands) measures a running backend: `memory`, `times <set>`, `alloc`, `held`, `entry`. The sets are in `docs/bench-stations.txt`: `dev` (5 starts), `full` (20), and `mini` (3 starts of the offline mini profile, a smoke test only). `BENCH_HORIZON=all` (#274) makes `times` and `browser` search over the whole timetable; without it they search the default 4 weeks.

`scripts/bench.sh browser <set> <file> <today>` times the browser engine instead (#33): Node loads the compiled engine from `frontend/engine/` the way the browser engine check does, loads the browser data file for that today, and searches from each start of the set at transfers 0–5 (wait 0–180 min, no journey limit, one thread, as in a browser's worker). Each count's searches run twice (#187): fresh, each after a search from another start, so it runs from round 0 (the set needs at least two starts), and raised, each after the same start's search with one transfer fewer, from which engines before 2026-12-25 go on. It prints one line per search, `kind start transfers stations searchMs` (`kind` `fresh` or `raised`, `searchMs` as in `times`), then p50 and p95 per transfer count of the fresh searches, then of the raised ones (`perf-check` reads the fresh ones). For the share of a part of the search, such as the fallback scans, use a CPU profile (`node --cpu-prof`), not a timer in the engine (#81). It needs no running app, only:
- the engine: `scripts/engine.sh build` (writes `frontend/engine/`);
- Node 22 or later on the PATH;
- a browser data file, gzipped or not: one the app wrote after its last load, `backend/data/browser-data/browser-data-<version>.bin.gz` (full data; `browser-data-dev/` for the dev profile, `browser-data-mini/` for the mini profile). There is one per region (#258); the bench sets start in Europe, whose version is `/api/browser-data`'s top-level `version`. Use the `today` it answered (`scripts/api.sh` or the browser), since it decides which days are past.

Windows (Git Bash), dev data:
```
ls backend/data/browser-data/
scripts/bench.sh browser dev backend/data/browser-data/browser-data-<version>.bin.gz 2026-11-25
```
For full data use the set `full`. The file holds one dataset only, so its set must match: a start that reaches no station (as one missing from the file does) stops the run with an error.

### Full-data check of `perf` (#34)

`scripts/bench.sh perf-check <dev|full|mini> [set] [perf-ref]` is the one command that clears the pinned "Full-data check of `perf`" list (#30). The set defaults to the data set's name, `perf-ref` to `origin/perf`; it compares with `origin/main`, so fetch both first. It needs the zips of the data set (`backend/data/gtfs/`, `gtfs-dev/` or `gtfs-mini/`), JDK 25 (from `$JAVA_HOME/bin`, else the PATH), Node 22+, Maven and a free port 8081, and nothing else running that searches (it does not touch `data/gtfs-store.bin` or a running app on 8080). It runs in three steps:
1. **Main's results.** At the merge base of `origin/main` and `perf` (where `perf` branched off, or `main` as last merged into it), it records the set's starts in same-result mode (`SearchSnapshot`).
2. **Each commit.** It walks the first-parent commits of `perf` since then in order (each merged pull request, each merge of `main`), plus the commit before the first. For each it builds the jar and the browser engine in a git worktree, parses the zips into that commit's own store (a commit may change the store's format, or what a load keeps), then starts it fresh from that store with `-Xmx3g`, warmer off, and measures: idle live heap after a GC (`memory`), Europe's browser file's size, each region's gzipped file size as `/api/browser-data` lists it (a commit from before regions has Europe's only), and p50 and p95 of the 5-transfer searches on the server (`times`) and in the browser engine in Node (`browser`), for the day the run started.
3. **Perf's results.** It records the tip of `perf` the same way as step 1 and compares the two.

Windows (Git Bash), full data (several hours: each commit parses all zips, ~6 min, then searches every start):
```
git fetch origin main perf
scripts/bench.sh perf-check full
```

Output goes to `backend/data/perf-check/<data set>-<date>-<time>/`, one folder per commit (`build.log`, `app.log`, `server-times.txt`, `browser-times.txt`); the worktree stays in `backend/data/perf-check/worktree/` for the next run. At the end it prints, and keeps in `table.txt`:
- one row per commit: `kind` is `before` (the commit the first change is measured against), `pr` (a merged pull request), `main` (a merge of `main`, not a change of `perf`'s own) or `commit`; then each metric with its change from the row above, in %. Lower is better for all of them.
- `verdict`: `no 5 % gain` if no metric improved by 5 % or more, `costs > 2 %` if one got worse by more than 2 %, else `ok`. Hold each `pr` row against the target its line in the pinned issue names: a gain on another metric doesn't count, and a single run's times move by a few % on their own, so re-run a borderline change before reverting it.
- a second table, also in `regions.txt` (the sizes in `region-sizes.tsv`): one row per commit, each region's gzipped file in KB with its change from the row above (`-` where the commit has no such region), and `grows > 2 %: <regions>` for each region whose file grew by more than `MAX_COST_PCT` and by at least `MIN_COST_BYTES` (1 kB: the smallest files are 7–10 kB, where a few stations more swing the size by several %), else `ok`.
- the comparison (`same-result.txt`): `same result: … finds what … finds`, or `DIFFERENT RESULT` with the count of differing lines and the first 20 (all of them in `same-result-diff.txt`, `<` main, `>` perf). Both recordings stay as `main-same-result.txt.gz` and `perf-same-result.txt.gz`.

Start it early in the day: stores parse with the day they are parsed on, so a run that passes midnight can compare different days (it warns at the end). `scripts/bench.sh perf-check mini` runs every step on the gtfs-mini feeds in a few minutes (`scripts/mini-data.sh` first), as a smoke test with meaningless numbers.

## Measurements of earlier versions

Numbers of code since replaced or removed are in [research/measurements-history.md](research/measurements-history.md):
Measurements, Baselines and the search gate test of the first engine, the slowest search and the wait at changes
(S33, S34), Rust engine on the server against the Java search (#337, #341), Productive limits, Raising the transfer
count (#187) and the steps of the compact search store (S18 to S23).

## Parallel GTFS parse (#137, 2026-11-28)

Full data (49 zips), `-Xmx8g`, compact object headers, port 8081, no other big process, working set sampled every 2 s. The loader parses `railradius.gtfs.parse-threads` zips at once and applies them in file-name order. The store from both runs, built the same day, is byte-identical (`cmp`), and so it is on the dev feeds.

| | Sequential (`main` at 70b33dc) | 4 parse threads |
|---|---|---|
| Parsing the feeds | 406 s | 196 s |
| `gtfs_great-britain.zip` / `gtfs_germany.zip` | 149 s / 95 s | 186 s / 125 s (in parallel, slower each) |
| Merge, timetable store, writing the store | 98.5 s | 97 s |
| Whole load, start to store written | **504 s (8.4 min)** | **293 s (4.9 min)** |
| Peak working set | 4.2 GB | 4.8 GB (end of parsing) |

The parse is bounded by `gtfs_great-britain.zip`, so more threads gain little: with 4, the three next biggest feeds and all small ones finish while it runs. Each parsing feed holds its raw tables, so more threads raise the peak; 8 GB heap (`perf-check`'s `PARSE_HEAP`) leaves room. (With the loader of 2026-12-26 a whole load takes about 35 s, see below.)

## A store build in about 35 s (2026-12-26)

The 100 zips of 24 December (4.4 GB), each build in a process of its own, zips in the disk cache unless noted, Ryzen 5 3600XT (6 cores, 12 threads), 16 GB, zips on a hard disk, compact object headers. Every build gave the same store, sanity report and browser files, byte for byte.

| | Before | Now |
|---|---|---|
| App, `-Xmx5g`, until the browser files are written | 477, 482, 506 s (2 parse threads) | **32.1, 34.4, 35.4, 35.5, 41.3 s** (4 parse threads) |
| The same with nothing in the disk cache | not measured | 55 s (one run) |
| Refresh's `build` step on 2 processors | 726 s, `-Xmx3g`, 1 parse thread, 3.5 GB | **45.5, 46.2 s**, `-Xmx2g`, 2 parse threads, 2.4 GB |
| Largest heap in use after a collection (refresh's form) | 3.1 GB while the store is built | 1.2 to 1.4 GB while parsing |

What did it, by step: hash, check and browser files beside the other work 20 s; trips as columns 130 s; each file read once and on its bytes the rest. The app also builds the store with `-Xmx3g`. On Linux (WSL2, Ubuntu 26.04, Java 25.0.5.1) the refresh's `build` with `-Xmx2g` took at most 2.5 GB and gives the store that Windows gives with the same clock data (`tzdb.dat` 2026f): a Java with other clock data gives another store. Its time was not measured, as it read the zips through Windows. Not measured on the live server.

## Memory of a reload (2026-12-21)

_Measured before the loader of 2026-12-26 (above); a reload beside the served data was not measured since._


`reload-gtfs` on the full data (96 zips, 48,813 stations) in an app already serving it, compact object headers, port 8081, dev machine with 16 GB and the usual programs open, working set sampled every 5 s. The old graph is served until the new one is built, so both are in memory.

| Heap, parse threads | Load | Working set before / peak | Working set after the load |
|---|---|---|---|
| `-Xmx8g`, 4 | Stopped after 4 min with 84 MB of RAM free | 1.5 / 5.8 GB | |
| `-Xmx5g`, 2 | 493 s, no full GC | 1.4 / 5.4 GB | 5.4 GB, unchanged for 8 min |
| `-Xmx5g`, 2, `-XX:G1PeriodicGCInterval=60000` | 492 s, no full GC | 1.4 / 5.4 GB | 5.4 GB, unchanged for 5 min |
| `-Xmx5g`, 2, full GC at the end of the load | 517 s | 1.8 / 5.4 GB | **3.3 GB** within seconds (the GC: 0.12 s, 4,704 → 901 MB live, heap 3,080 MB) |

A reload at `-Xmx3g` ran out of heap on 2026-12-18. `start.bat` therefore runs `-Xmx5g`, then with 2 parse threads, since 2026-12-26 with the default 4. G1 shrinks the heap only when over 70 % of it is free (`MaxHeapFreeRatio`) at the end of a marking or full collection, which the periodic collections did not reach in 5 min.

## Server size (S25, 2026-10-13)
Full data (fresh-parse store), compact object headers, port 8081, set up like the server: `gtfs.directory` an empty folder (no zips), admin token unset, warmer on unless noted. Each line a fresh app. "Burst" = 8 large 5-transfer streams at once (Stockholm, Bruxelles-Midi, København, Roma, München, Basel, Wien, Paris), then "load" = S15's 5 clients × 6 searches over the 20 full starts, 4 and 5 transfers alternating. Full GCs exclude the ones `bench.sh memory` forces.

| Heap, permits | Outcome | Full GCs | Live heap afterwards | Peak working set |
|---|---|---|---|---|
| `-Xmx640m`, 2 | Burst: 5 of 8 got the `error` event (out of memory); load: 10 of 30 | 683 | 485 MB | 819 MB |
| `-Xmx768m`, 2 | All `done` | 32 | 715 MB | 958 MB |
| `-Xmx1g`, 2 | All `done`, last burst stream after 12.6 s | 1 | 715 MB | 1,204 MB |
| **`-Xmx1280m`, 2** | All `done`, last burst stream after 11.0 s | **0** | 724 MB | 1,467 MB |
| `-Xmx1280m`, 4 | All `done`, last after 11.2 s | 8 | 1,044 MB | 1,465 MB |
| `-Xmx1536m`, 4 | All `done`, last after 10.2 s | 0 | 1,062 MB | 1,715 MB |

Idle live heap 279 MB. Each permit keeps its ~160–180 MB scratch, and stored results are ~1.3–1.8 MB, so with 2 permits the heap settles at ~720 MB. A 9th and 10th stream during the burst were turned away as busy.

CPU (`-Xmx1280m`, warmer off, `-XX:ActiveProcessorCount` set, `bench.sh times full` once each, ms; same machine-speed caveat as S24):

| Processors | 3 transfers p50 / p95 | 4 transfers p50 / p95 | 5 transfers p50 / p95 | Burst of 8, last `done` |
|---|---|---|---|---|
| 2 | 770 / 1,687 | 1,821 / 3,390 | 2,987 / 5,178 | 16.2 s |
| 4 | 574 / 1,084 | 1,274 / 2,375 | 2,010 / 3,444 | 12.9 s |
| 12 | 462 / 867 | 1,018 / 1,642 | 1,479 / 2,456 | 9.2 s |

## On the live server (#351, 2026-12-22)
railradius.de itself (netcup VPS Lite 2, 4 shared vCores, 8 GB) right after the release of that day: `dev` at 7d4d16e, full data store of 2026-12-21 (96 feeds), `-Xmx2g`, the service as visitors get it, so with the warmer on. The `full` starts of `bench-stations.txt`, one search after the other over localhost with the admin token, minimum change time 1 min. 17 of the 20 count: Hegyeshalom and Brennero have new IDs in Austria's new feed (#366), and Vienna's result was already stored. The `done` event's `calculationTimeMs`, ms:

| Transfers | p50 | p95 / max |
|---|---|---|
| 3 | 466 | 865 |
| 5 | 887 | 1,299 |

With 17 starts, p95 is the slowest one. The warmer may have run some 5-transfer searches in advance or slowed others down, so compare these numbers with the [dev machine's tables](research/measurements-history.md) only roughly. Seven large 5-transfer searches at once (an eighth had one of the two old IDs) were all answered, the last after 7.0 s. Resident set 2,186 MB before and 2,703 MB after, also the peak, so the server's 8 GB leave plenty of room.

## Search horizon: 4 weeks by default (#274, 2026-12-18)
Full data store of 2026-12-15 (copied, not rebuilt), today 2026-12-18, the `full` starts of `bench-stations.txt` without `slovakia:5613850`, which the store no longer holds (19 starts), wait 0–180 min, no journey limit, dev machine (Ryzen 5 3600XT, 12 threads), one run each. Base: `dev` at ae45d2d (a year as weekday × 6-week period); `4w` and `all` the two horizons of #274 (`BENCH_HORIZON`). Server: `bench.sh times full` against `-Xmx3g`, warmer off, sum and p50 / p95 over the starts, ms:

| Transfers | Base | 4w | all |
|---|---|---|---|
| 3 | 5,545 (265 / 808) | 4,545 (223 / 762), 1.22× | 5,680 (279 / 831) |
| 4 | 7,536 (452 / 696) | 6,602 (412 / 657), 1.14× | 8,791 (484 / 1,448) |
| 5 | 8,377 (493 / 755) | 7,364 (442 / 653), 1.14× | 8,465 (490 / 789) |

Browser engine in Node (`bench.sh browser`, Europe's file, the same today), fresh searches p50 / p95, ms:

| Transfers | Base | 4w | all |
|---|---|---|---|
| 1 | 65 / 507 | 45 / 358 | 70 / 531 |
| 2 | 410 / 1,422 | 321 / 1,077 | 371 / 1,438 |
| 3 | 1,799 / 3,041 | 1,178 / 2,660 | 1,488 / 2,964 |
| 4 | 2,443 / 4,021 | 2,114 / 3,502 | 2,699 / 3,897 |
| 5 | 2,825 / 4,226 | 2,453 / 3,637 | 2,691 / 4,133 |

Stations reached at 5 transfers, summed over the starts: base and `all` 364,534 each, `4w` 361,076 (−0.95 %; none added). `all` searches as the base did (its gtfs-mini recordings equal the base's), so its numbers differ from the base's by run-to-run spread only (the 4-transfer p95 of 1,448 is one slow search).

## Search by days first (2026-12-25)

### Browser engine since 2026-12-25

The search by days first (`engine/src/search/`, decisions.md) against the one before, in Node on Europe's browser file of 24 December, 20 `full` starts, wait 5-180 min, three runs of each search, alone on the dev machine. p50 / p95 in ms:

| Transfers | Before | Now | Factor |
|---|---|---|---|
| 0 | 1.4 / 6.4 | 0.8 / 4.1 | 1.8 / 1.6 |
| 1 | 19 / 63 | 12 / 34 | 1.5 / 1.9 |
| 2 | 91 / 352 | 44 / 104 | 2.1 / 3.4 |
| 3 | 544 / 1,266 | 97 / 166 | 5.6 / 7.6 |
| 4 | 1,120 / 1,959 | 144 / 217 | 7.8 / 9.0 |
| 5 | 1,321 / 2,162 | 186 / 261 | 7.1 / 8.3 |

Within a journey limit, 5 transfers, one run: 5 h 1,424 / 2,430 to 78 / 381, 10 h 1,342 / 2,174 to 284 / 852, 24 h 1,373 / 2,158 to 682 / 1,234. The loaded timetable takes 83 MiB instead of 170, and a search with 5 transfers adds 45 (largest start 64) instead of 267 (538). On the page in Chromium (8 starts) the last station is drawn 454 instead of 1,945 ms after Go with 5 transfers, and 330 instead of 1,212 with 3.

### Server since the new engine

Full data of 24 December, 20 `full` starts, wait 5-180 min, `-XX:ActiveProcessorCount=4 -Xmx2g`, no warmer, one run, times at a client on the same machine, p50 / p95 in ms. 6 to 10 transfers with a build whose limit was raised:

| Transfers | Last station before | Now | 8 clients at once before | Now |
|---|---|---|---|---|
| 1 | 42 / 115 | 29 / 81 | | |
| 3 | 314 / 579 | 152 / 189 | | |
| 5 | 551 / 837 | 205 / 222 | 1,779 / 4,977 (3.2 searches/s) | 537 / 748 (14.9/s) |
| 6 | | 221 / 241 | | 570 / 1,076 (13.3/s) |
| 8 | | 270 / 303 | | 707 / 1,467 (9.9/s) |
| 10 | | 291 / 318 | | 923 / 1,306 (8.9/s) |

The first station comes after 10 to 15 ms as before. Setting a journey limit after a search with 5 transfers: 5 h 69, 10 h 137, 24 h 274 (before 75 to 133, cut from the stored result). Peak working set 1,985 MB with up to 10 transfers, before 2,610 with up to 5. The timetable of a day is built in about 0.4 s at the first search. About 110 ms of a search with 5 transfers are Java's: JSON and gzip.

The engine's processor time per search in ms, without what sending takes: mean of 6 starts from Paris to a small station in Finland, wait 0-180 min, the better of 2 runs, 4 threads. The rate limit's costs come from it (`SearchRateLimiter`).

| Transfers | 4 weeks | 4 weeks, limit 6 h | 12 h | 24 h | Whole timetable |
|---|---|---|---|---|---|
| 1 | 26 | 15 | 10 | 13 | 78 |
| 3 | 111 | 138 | 208 | 255 | 250 |
| 5 | 179 | 304 | 809 | 1,197 | 369 |
| 10 | 492 | 583 | | 5,888 | 708 |

Before rides were pruned per day and the whole timetable got the first pass (`docs/decisions.md`, 26 December): 192 with 5 transfers over the 4 weeks, 833 within 24 h, 1,119 over the whole timetable, 4,494 with 10. Memory in the browser after 6 searches, with the timetable's 79 MiB: 168 MiB with 5 transfers over the 4 weeks (before 146), 230 over the whole timetable with 10 (496), 193 with 10 within 8 h (153), and 647 with 10 within 24 h (343), the most a search takes.

## Browser data file (#9, 2026-11-24)
The timetable browsers search on (`BrowserDataFile`), built from the served graph after each load and served gzipped (level 9, JDK). Dev machine, full data unless noted. Variants measured once with a throwaway program; Brotli with Node's zlib (window 24).
| File | Raw | gzip -9 | Brotli 11 |
|---|---|---|---|
| `gtfs-store.bin` | 168.2 MB | 50.8 MB | 31.3 MB |
| Trimmed: no trip IDs, route names, trip infos, translated names, parent stations | 121.1 MB | 39.8 MB | 25.1 MB |
| + departures and regular departures derived on reading | 77.2 MB | 18.1 MB | 10.0 MB |
| + times as differences within each trip (**the format**) | 77.5 MB | **7.8 MB** | 5.1 MB |

- Brotli would save 2.7 MB more, but needs a library (the JDK has none) and took ~110 s at quality 11 on this file; gzip -9 takes ~9 s.
- Built by `BrowserDataStore` in **16 s** after a start or reload, off the request path (the manifest answers 404 until then). It allocates the event arrays once more (~70 MB) while it writes.
- Reading it back, departures and regular departures derived, takes **0.6 s** on one JVM thread (the store file: 0.15 s). The browser engine (Rust, #273) reads Europe's file of 2026-12-13 in **0.34 s** in Node (TeaVM's: 0.67 s).
- Dev data: 0.3 MB gzipped (3.0 MB raw), built in 0.7 s.

**Format version 8 (2026-12-25)**, full data of 24 December, the same store, before and now, gzipped by the app. Every value reads back the same in all eight regions.

| Region | Raw before | Now | Gzipped before | Now |
|---|--:|--:|--:|--:|
| europe | 18.50 MB | 11.25 MB | 4.49 MB | 3.10 MB |
| japan | 6.07 MB | 3.71 MB | 1.46 MB | 0.96 MB |
| east-asia | 1.83 MB | 1.00 MB | 603 kB | 446 kB |
| oceania | 0.84 MB | 0.57 MB | 188 kB | 128 kB |
| north-america | 0.58 MB | 0.35 MB | 163 kB | 106 kB |

- What of Europe's file is left, gzipped: times 1.06 MB, base times 0.33, stop sequences 0.29, day patterns 0.45 (the patterns 0.17, each trip's 0.27), each trip's sequence and profile 0.34, station names and IDs 0.33, coordinates 0.17, rare departures 0.05 (as bits 0.19).
- In Node, 11 fresh processes each: loading Europe takes 325 ms (321–336) instead of 320 (319–336), unzipping 27 instead of 40, and the loaded engine 79 instead of 84 MiB.
- Tried and no smaller: arrivals and departures apart, times against the last profile of the same stop sequence, a trip's base against the last one of its sequence or profile. Coordinates as differences of 5 decimals would save another 25 kB.

## China, the first feed outside Europe (#202, #104, 2026-11-29)

Full data with and without `gtfs_china.zip` (3,250 stops, 11,569 trains), the same jar, `-Xmx1280m`, compact object headers, warmer off, on the dev machine. The store without China was built at 21:11 UTC, before 20 zips were downloaded again; the one with China at 22:43 UTC from the newer zips. So the search times and reached stations differ by those feed updates too (reached stations by ±0.3 % per European search, both ways), not by China alone.

| | Without China | With China |
|---|---|---|
| `gtfs-store.bin` | 140.5 MB | 147.0 MB |
| Stations | 34,044 | 37,287 (+3,243) |
| `rail-tracks.bin` | 114 MB (Europe) | 154 MB (Europe and China's box: 17.1 M points, 1.47 M junctions, 1.85 M chains) |
| `rail-tiles.pmtiles` | 18.4 MB (Europe) | 54.7 MB (the planet: 314,701 tiles, z3–z12, 15.9 M features) |
| Browser data file | 5.09 MB | 5.57 MB |
| Live objects, idle (`GC.class_histogram` total) | 399 MB | 482 MB |
| `bench.sh memory` after `times full`: live heap / peak working set | 674 / 1460 MB | 765 / 1470 MB |
| `times full`, 5 changes, p50 / p95 | 1565 / 2078 ms | 1753 / 2258 ms |
| `times full`, all, p50 / p95 | 153 / 1813 ms | 169 / 1904 ms |

- `bench.sh memory`'s idle live heap was too noisy to compare here: 389 and 505 MB on two starts without China. The histogram totals count live objects only.
- China fits the server: +83 MB of live objects, and the heap after the full benchmark stays well under `-Xmx1280m`.
- A search from Kunming with one change reaches 1,780 stations in 195 ms, Vientiane (Laos) directly in 10 h 4 min, its line on track all the way. The track network reaches 99 % of the stations.
- The world tiles build in 1.7 min from the planet's rail-only copy (579 MB, 20 min with osmium from the 96 GB planet), Planetiler's heap peaking at 5.8 GB of the script's 10 GB. #104's 3 h 18 min were from the full planet.
- The tiles' bounds are cut to Web Mercator's ±85.0511°: with the planet's ±90° from its header, MapLibre drew no basemap at all.

## Map and name files (#416)
Measured on the dev machine (12 threads, 16 GB) on 2026-12-28: `scripts/map-files.sh world` on the rail and names copies of the planet of 2026-11-23 and the full store, in the page cache. "Before" is the sum of the steps the three scripts ran until then, without their three packagings (about 3 s each); the region cuts were due only after a new copy.

| What changed | Before | `map-files.sh` |
|---|---:|---:|
| Nothing | about 90 s | 4.5 to 5.5 s |
| The store, other lines uncovered | about 90 s | 13.7 to 19 s |
| The store, the same lines | about 90 s | 5.8 s |
| New rail and names copies | about 138 s (11 region cuts 48, untimed lines 16, tiles 40, tracks 25, names 8) | 67 s |

- The new copies were timed with every heap at 2 GB (`_JAVA_OPTIONS`); the least free memory was 0.9 GB. The scripts' own heaps are 4 GB for the rail layer, 3 GB for the untimed layer, the tracks and the parent of the tiles, and 2 GB for the names. One earlier run that started with 5.5 GB free took 158 s for the tiles alone, as the machine ran out of page cache.
- A new planet file is read once, for both copies (#416): see below. The copies there are now are written once more after this change, as their records name no filter version; so are those of the other extracts.

**Reading the planet (2026-12-28, #416):** `scripts/rail-extract.sh` on the planet of 2026-11-23 (96 GB, hard disk), both copies due, the jar already built (packaging it adds about 30 s), the dev machine with 6.6 GB free:
- **7 min 38 s**, of it the relations 2 s, the ways (31 GB) 2 min 25 s and the nodes (64 GB) 5 min: about 210 MB/s, the disk's speed. The processor is busy for 20 min of core time, 2.6 cores on average, so a faster disk would help and more cores would not.
- **Memory:** `-Xmx3g`; the peak working set was 2.5 GB, at most 1.04 GB live after a collection, and at least 3.9 GB stayed free.
- **Copies:** `planet.rail.osm.pbf` 593 MB, `planet.names.osm.pbf` 90 MB, the same bytes after the header block as `osmium tags-filter` 1.19.1 wrote from the same file, and the tiles, the lines without timetable, the track network (but for its header hash) and the station names built from them are the same.
- **Before:** osmium read the file four times since the train routes came (#247), about 34 min (file times of one run on 2026-12-18).

## Japan, the first feed of world data phase 1 (#244, 2026-12-13)

Full data (51 zips as downloaded by 2026-12-12) without and with `gtfs_japan.zip` (jbb all-Japan, 45 MB), each parsed fresh by the jar of PR #271 (`japan-jbb` at 51e641f), today 2026-12-13, compact object headers, warmer off, dev machine with nothing else running. Search times are the stream's `calculationTimeMs`, one search each, `-Xmx3g`.

| | Without Japan | With Japan |
|---|---|---|
| Parse of all zips (`-Xmx8g`, 4 parse threads) | 300 s | 322 s (Japan's zip: 31 s on its thread) |
| Trips / stop events / stations | 502,106 / 6.53 M / 37,307 | 608,932 (+21 %) / 8.06 M (+23 %) / 44,834 (+7,527) |
| Store in memory (`Timetable store built` line) | 187.7 MB | 228.5 MB |
| `gtfs-store.bin` | 101.2 MB | 137.9 MB |
| Start from the store | 6.0 s | 6.0 s |
| Live heap after a GC, idle / after two 5-transfer searches | 557 / 790 MB | 594 / 846 MB |
| Browser files, gzipped | Europe 3.73 MB, east-asia 0.40 MB | the same, plus Japan 1.46 MB |
| `/api/station-labels` (all regions) | – | 4.95 MB raw, 1.22 MB gzipped (per region since #244: below) |

- European searches don't change: each searches only its own network (`StoreNetworks`), so the 20 `full` starts at 3 and 5 transfers took the same time ±5 % with and without Japan.
- Japan, 5 transfers, from Tokyo, Shinjuku, Shin-Osaka, Nagoya, Hakata, Kōchi and Sapporo: 7,126–7,175 stations each, 158–629 ms on the server (before #267's engine), and 1,501 ms p50 / 1,578 p95 in the browser engine in Node with #267 (Japan's browser file; 3 transfers 1,239 / 1,475 ms). Per station reached it costs about 3× a European search: dense commuter networks with many departures per station.
- The server's heap with #267 merged (dev 47ed9de plus #271), `-Xmx1280m`, 2 searches at once, 6–7 pairs of large 5-transfer searches: no OutOfMemoryError and no failed search, with or without Japan, but the heap stays close to the limit. After young collections it sat at ~1.19 GB at p95 in both, and one world run needed 4 full GCs, with 985–1,118 MB live after them. Without #267 (S25) a full-data search held ~200 MB; #267 adds ~50 MB of scratch per permit and 21 MB of store.
- So the server (4 vCores, 8 GB) still fits; the heap does not have the margin it had. Raising it to `-Xmx2g` costs nothing the VPS lacks (the process used ~1.5 GB working set at 1280m) and gives the other phase-1 feeds room. Decided 2026-12-13: same server, `-Xmx2g`.

South Korea (`gtfs_south-korea.zip`, Korail from mkuran, 5.5 MB) on top, parsed fresh on 2026-12-13: +2,023 trips and 267 stations, `gtfs-store.bin` 137.9 → 138.5 MB, the east-asia browser file 0.40 → 0.43 MB gzipped, the others unchanged; a 3-transfer search from Seoul reaches all 260 of its stations in 3 ms. Japan's track box (`scripts/rail-tracks.sh world`) makes `rail-tracks.bin` 154 → 159 MB (MiB, as above); the network reaches 99 % of the stations.

Malaysia (`gtfs_malaysia.zip`, KTMB, 46 kB) and Thailand (`gtfs_thailand.zip`, 41 MB of all modes, of which only the Airport Rail Link and Red Lines load) on top, parsed fresh on 2026-12-15 by dev of that day (with #280–#283): 54 zips in 341 s at `-Xmx8g`, 622,337 trips, 45,277 stations, `gtfs-store.bin` 148.4 MB (the two feeds' share is small: 379 KTMB trips and the Thai headway runs; the rest of the growth since 2026-12-13 is dev's), the east-asia browser file 0.43 → 0.44 MB gzipped. From KL Sentral a 3-transfer search reaches all 154 KTMB stations in 23–32 ms. The Southeast Asia track box makes `rail-tracks.bin` 159 → 160 MB (MiB).

Amtrak (`gtfs_amtrak.zip`, 19 MB) and VIA Rail (`gtfs_via-rail.zip`, 1 MB) on top, parsed fresh on 2026-12-15: 56 zips in 326 s at `-Xmx8g`, 623,948 trips, 46,172 stations, store in memory 268.5 MB. The North America track box (`-131,24,-59,59.5`, the US network mostly freight) makes `rail-tracks.bin` 160 → 209 MB (MiB; 23.4 M points, 1.97 M junctions), not near Europe's size, so the whole box stays. Live heap after a full GC, idle after a few searches: 762 MB (594 MB on 2026-12-13 with Japan; the growth is the track network, the new feeds and dev's changes since), well under the server's `-Xmx2g`. Chicago Union Station, 3 transfers: 513 stations (31 in Canada) in 232 ms; Toronto: 528 in 77 ms.

The 24 US and Canadian commuter feeds on top (#244), parsed fresh on 2026-12-15: 80 zips in 319 s at `-Xmx8g`, 634,341 trips (+10,393 in the store; their 72,000 trips include feeds with one trip per date, which fold into day patterns: UP Express publishes 28,502), 47,177 stations, store in memory 272.7 MB. Live heap after a full GC, idle after a few searches: 905 MB (762 MB before), under `-Xmx2g`. 3 transfers: New York Penn 1,098 stations in 487 ms, Chicago Union 1,181 in 52 ms, Toronto 1,136 in 12 ms.

Australia and New Zealand on top (#244: Transport for NSW 303 MB, Transport Victoria's V/Line, metropolitan and interstate zips, Translink SEQ, Adelaide Metro, Auckland Transport, Metlink), parsed fresh on 2026-12-15: 88 zips in 525 s at `-Xmx8g` (Transport for NSW alone 26 s), 654,581 trips, 48,193 stations (1,016 in the new `oceania` region), store in memory 284.0 MB, `gtfs-store.bin` 153 MB, the oceania browser file 0.2 MB gzipped. The Oceania track box (`136,-47.5,179,-24`, Adelaide to Brisbane and New Zealand) makes `rail-tracks.bin` 209 → 213 MB (MiB). Live heap after a full GC, idle after a few searches: 746 MB (905 MB measured after the commuter feeds, in a server that had run more searches), under `-Xmx2g`. 3 transfers: Sydney Central 831 stations in 1,023 ms (the first search after the start), Melbourne Southern Cross 678 in 70 ms, Brisbane Roma Street 816 in 66 ms, Auckland Waitematā 47 in 11 ms.

The tier 5 feeds on top (#244: Israel's national feed 140 MB, Georgia, Armenia, Bosnia, Morocco, Costa Rica, São Paulo's CPTM in SPTrans's feed, Jakarta's KRL), parsed fresh on 2026-12-15: 95 zips, started after 553 s at `-Xmx8g` (Israel alone 22 s), 660,776 trips, 48,704 stations (africa 73, latin-america 132, middle-east 70, all new regions), store in memory 287.0 MB, `gtfs-store.bin` 155 MB. Browser files, raw / gzipped: africa 19.8 KB / 7.1 KB, latin-america 55.6 KB / 10.2 KB, middle-east 23.4 KB / 7.7 KB, east-asia (with Indonesia) 1.33 MB / 0.46 MB, europe (with Bosnia and the Caucasus) 15.7 MB / 4.03 MB, the others unchanged. Six track boxes (Caucasus, Israel, Morocco, Costa Rica, São Paulo, Jakarta) make `rail-tracks.bin` 213 → 215 MB (MiB); the network reaches 100 % of the stations. Live heap after a full GC, idle after a few searches: 759 MB (746 MB before), under `-Xmx2g`. 3 transfers: Tbilisi 121 stations in 5 ms, Tel Aviv Center 69 in 44 ms, Casa Voyageurs 72 in 26 ms, Heredia 33 in 14 ms, Brás 97 in 187 ms (the first search there), Manggarai 93 in 61 ms, Doboj 59 in 4 ms.

Station labels per region (#244), on that data (95 zips, 48,704 stations), measured from the store with `-Xmx3g -XX:+UseCompactObjectHeaders` and `curl -H 'Accept-Encoding: gzip'`. Before, the page always loaded `/api/station-labels`, all regions: 5.37 MB raw, 1.33 MB gzipped. Now it loads `/api/station-labels?region=` of each region its view shows:

| Region | Labels | Raw | Gzipped | Its browser file, gzipped |
|---|--:|--:|--:|--:|
| europe | 34,218 | 3.90 MB | 964 kB | 4.03 MB |
| japan | 7,531 | 752 kB | 150 kB | 1.46 MB |
| east-asia | 3,764 | 367 kB | 78.6 kB | 0.46 MB |
| north-america | 1,900 | 203 kB | 46.4 kB | 0.16 MB |
| oceania | 1,016 | 124 kB | 25.2 kB | 0.19 MB |
| latin-america | 132 | 14.6 kB | 3.5 kB | 10.2 kB |
| middle-east | 70 | 7.2 kB | 1.8 kB | 7.7 kB |
| africa | 73 | 7.2 kB | 1.7 kB | 7.1 kB |

A visitor in Europe saves 0.37 MB, one in Oceania 1.31 MB, one in Israel 1.33 MB of 1.34. The all-regions answer stays for a page whose `/api/browser-data` fails.

## Station name sources (#205, 2026-12-02)

`scripts/station-names.sh` (dev machine, osmium-tool 1.19.1, Europe's `europe.osm.pbf` of 2026-11-27 in `RAIL_TILES_WORK=E:/TMP/osm-rail`):

| Step | Dev area | Europe |
|---|--:|--:|
| Names copy (`<name>.names.osm.pbf`, one osmium pass when the rail-only copy is up to date) | not timed apart (the whole run with packaging the backend: 15 s) | 2.5 min, 28 MB |
| Reading it (`StationNameSources`) | < 1 s | 1 s: 1,407 cities, 17,468 towns, 365,195 villages, 58,035 stations |
| Wikipedia titles, empty cache | 2 s (476 items) | 115 s (17,363 items, 9 queries) |
| Wikipedia titles, cache up to date | 0 s | 0 s |

- Titles found: Europe en 16,084, de 14,937 of 17,363 items; `wikipedia-titles.json` 3.1 MB.
- With the extract new and the cache from the last build, a rebuild takes the read of the extract plus the items new since then, so about 3 min for Europe. When both copies of an extract are due, `rail-extract.sh` reads the extract once for both.
- Before, with `wbgetentities` (50 items per request, 4 at once): 33 min for Europe, almost all of it waiting out 132 HTTP 429 answers with a `Retry-After` of about a minute. The prototype's Overpass queries took about 40 min for the places alone.
- The planet (2026-12-09, `scripts/station-names.sh world`, the planet of 2026-11-28, rail-only copy up to date): 10 min 15 s from an empty names copy, of it about 8 min for the osmium pass (`planet.names.osm.pbf` 90 MB) and 135 s for the titles of 73,047 items not cached from Europe's build; 23 s with the names copy and the cache up to date. Read: 11,840 cities, 102,833 towns, 1,553,918 villages, 129,891 stations; titles en 58,482, de 39,206 of 90,405 items; `wikipedia-titles.json` 14.6 MB.
- `station-names.json` (2026-12-09): written in under a second after the titles; Europe 3,583 places and 148 stations (names in scripts without a romanization), 457 KB; dev area one place (Wien), 0.2 KB. The server matches it against the full data's 34,044 stations in about 170 ms per language: en 1,635 names differ, de 1,672, of them about 1,240 romanized (BG 632, RS 323, GR 187, UA ~100), none left without a Latin letter. World: 16,375 places and 27,410 stations, 4.0 MB. Matched against the store with the China feed (37,287 stations): en 1,586 and de 1,625 names differ, in about 270 and 120 ms; 18 Chinese stations keep their Han name in both languages (of 3,206), as OSM names none of them in Latin letters within 300 m. The server needs it like the rail tiles: build it with `scripts/station-names.sh world` before a data deploy; without it names are only romanized.

## Track network (#110, 2026-11-28)
The graph journeys are routed on, of the dev area (Austria, Hungary, Slovakia), built by `scripts/rail-tracks.sh` from the extracts in `data/osm-rail/`:
- **Network** (`data/rail-tracks.bin`): 99,746 running track ways, 861,721 nodes; as the node graph (format 1) 877,420 edges, **17 MB** on disk and about the same on the heap. Read at start in 71 ms. As the junction graph (#112, format 2): 65,939 junctions, 81,638 chains, **7.6 MB** on disk.
- **Build time:** 11 s since #143 (32 s before), on 12 threads: each extract is read twice (ways, then nodes), its blocks inflated in parallel; plus packaging the backend.
- **Routing** (dev data, node graph, Wien Hbf and Budapest-Keleti with 1 change, 300 journeys to random reachable stations, nothing cached): 98.0 % of 3,421 stop pairs matched; every miss had a stop outside the three extracts (Břeclav, Tarvisio, Freilassing …). 15 ms per journey on average, 101 ms the slowest. Detours up to 4× the straight line are real (Semmering, Wien Meidling → Westbahnhof); Salzburg → Kufstein (2.9×) is wrong only on dev data, since the real route crosses Germany, which the dev extracts lack.

**Europe (#112, 2026-11-28).** Built with `RAIL_TILES_WORK=E:/TMP/osm-rail scripts/rail-tracks.sh europe` from the Geofabrik Europe extract of #98 (35.6 GB), `-Xmx12g` (the node-graph build peaked at 1.2 GB of heap in its GC log; the junction-graph build was not logged). Full data served with `-Xmx3g`, compact object headers; idle live heap after two `GC.run`s with and without the network on a fresh app.

| | Node graph (format 1) | Junction graph (format 2) |
|---|---|---|
| Size | 1,295,171 ways, 11,386,194 nodes, 11,611,265 edges | the same nodes as points; 977,656 junctions (8.6 %), 1,202,727 chains |
| File | 230 MB | **106 MB** |
| Build time | 13.6 min | **13.3 min** |
| Read at start | 0.8 s | 1.0 s (chain lengths and the grid computed at read) |
| Heap | +264 MB (585 vs 321 MB) | **+155 MB** (486 vs 331 MB): points 91 MB, grid 47 MB, chains and junctions ~25 MB |

Routing sweep on full data, 1 change, 60 random reachable stations from each of Wien Hbf, Budapest-Keleti, Salzburg Hbf, Paris Gare de Lyon, Madrid-Chamartín, München Hbf, Stockholm C, Milano Centrale, Warszawa Centralna and Amsterdam Centraal (each run its own random sample), fresh app, nothing cached, `/journey` time at the client:

| | Node graph | Junction graph |
|---|---|---|
| Stop pairs matched | 98.6 % of 8,953 | **99.4 %** of 9,343 |
| Per journey | avg 23 ms, p50 16, p95 56, max 716 | avg **20 ms**, p50 17, p95 44, max 258 |

- **Salzburg → Kufstein** now runs through Germany (Rosenheim): 1.70× the straight line, its southernmost point Kufstein itself.
- **Largest detours** are short hops in cities, up to 4× over 1–3 km (Praha hl.n. → Bubny or Holešovice, Milano Centrale → Porta Garibaldi, Torino Porta Susa → Porta Nuova, Frankfurt Hbf → Südbahnhof), where the track leaves the station the other way.
- **Misses:** track the network leaves out (Berlin's north–south S-Bahn tunnel, Copenhagen's S-tog, Hamburg's City-S-Bahn: likely `railway=light_rail` in OSM; tram-trains in Ansbach, Weißenburg, Chambéry), ferries (Villa S. Giovanni → Messina), and one stop with wrong coordinates: the `belgien` feed's `PASSAU HBF` lies 1° south of Passau (47.57 instead of 48.57), so its pairs find no track.
- **Server budget:** the deploy's `-Xmx1280m` keeps about 1,125 MB beside the network, above the `-Xmx1g` row of [Server size](#server-size-s25-2026-10-13), where every search finished (one full GC). The burst test was not run again with the network loaded.

**Light rail (#114, 2026-11-28).** OSM tags many S-Bahn lines `railway=light_rail` (Berlin's north–south tunnel, Hamburg's City-S-Bahn, Copenhagen's S-tog), and the Europe extract has 23,304 such ways (193,569 nodes, 1.7 % of the rail's). No tag tells S-Bahn from Stadtbahn and light metro: `usage=main`/`branch` is on Porto's metro and Frankfurt's U-Bahn too, `railway:traffic_mode` is on 10 % of the ways, and being joined to the rail network holds for the Köln and Düsseldorf Stadtbahnen and the Budapest HÉV as well as the S-Bahns. Sweep: 1 change, 60 journeys from each of the ten starts above plus Berlin Hbf, København H and Hamburg Hbf, the same seeded sample for every network (6,546 unique stop pairs), full data, against the junction graph as the baseline:

| Network | Pairs matched | Mainline lines off their route |
|---|---|---|
| Rail only (baseline) | 6,472 (98.9 %) | – |
| All light rail as rail | 6,521 (99.6 %) | Budapest-Keleti → Hatvan IC on the Gödöllő HÉV (7.1 km off), Nightjet into Köln on the Rhine-bank Stadtbahn (6.7 km), Berlin → Warnemünde RE on the Hermsdorf S-Bahn (6.7 km), København → Hamburg ECE on the Køge Bugt line (2.7 km) |
| Light rail at 2× cost, with sidings | 6,521 | Hamburg → Neumünster and Linköping via the AKN (20 km off), over a 181 m light rail link at Eidelstedt; the same at 3× and 5× |
| **Light rail running track at 2× cost** (built) | **6,521 (99.6 %)** | none over 100 m |

- **Gained:** 49 pairs, all S-Bahn and S-tog legs (Hamburg S1/S3, Berlin S1/S25 through the north–south tunnel, København A/B/C/E); none lost. Five matched lines got shorter as they now follow their own track (Berlin S42 Südkreuz → Schönhauser Allee 6.0 → 2.3 km, S9 5.9 → 2.5 km, Hamburg S1 Altona → Rübenkamp 4.2 → 0.7 km, the Karlsruhe S32 tram-train); no other line moved.
- **Cost:** 17,353 light rail running track ways; 11,547,248 points (+1.4 %), 980,530 junctions, 1,206,460 chains; **106.9 MB** (+1.3 MB); 13.3 min to build; read at start in 1.0 s. Heap not measured again: by the #112 breakdown about +4 MB (points, grid, the per-chain flag). Journeys avg 20 ms, p95 43, max 151, as before.
- **Dev area:** 99,746 rail and 822 light rail ways, 870,271 points, 65,984 junctions, 81,672 chains, 7.9 MB, 32 s.
- **Still missing:** tram-trains on street track (`railway=tram`: Baden-Baden → Karlsruhe Rheinhafen S7), the ferry and the stop with wrong coordinates above.

**Parallel PBF reader (#144, 2026-11-28).** The Europe extract built with the reader from before #143 (`70b33dc^1`) and with the parallel one (`70b33dc`), each jar run alone on the dev machine (12 threads, 16 GB), `-Xmx12g`, as `scripts/rail-tracks.sh europe` runs it; packaging not counted. Both files are byte-identical (`cmp`): 118,860,998 bytes, 12,812,755 points, 1,014,913 junctions, 1,258,374 chains.

| | Sequential (before #143) | Parallel (#143) |
|---|---|---|
| Build time | 13.7 min (824 s) | **7.4 min (441 s)** |
| Peak heap (GC log: before GC / live after GC) | 1.9 GB / 1.0 GB | 2.3 GB / 1.1 GB |
| Peak working set | 2.0 GB | 2.5 GB |

- The parallel reader keeps several inflated blocks in flight, so it peaks about 0.4 GB higher. `HEAP=12g` can stay: the heap never grew past 2.4 GB committed, so the limit costs nothing, and it leaves room for a larger extract.

**Rail-only extract (#142, 2026-11-29).** `scripts/rail-tracks.sh` now reads each extract's rail-only copy (`scripts/rail-extract.sh`, written by the tile build already). Reading the extracts: dev **1 s** instead of 16 s, Europe **12 s** instead of 7.3 min (439 s); packaging the backend not counted. Built from the full and from the rail-only extracts (Europe: the same `europe.osm.pbf` of 2026-11-27), `cmp` finds the files equal except bytes 9–40 (dev 8,751,175 and Europe 118,860,998 bytes): the header hash, which `TrackNetworkExtract` takes over the input files' names and sizes so the file names its downloads, and which nothing reads back. Every byte of the network is the same.

## Rail tiles (#93, 2026-11-27)
The rail-only basemap tiles of the dev area (Austria, Hungary, Slovakia), built by `scripts/rail-tiles.sh` on the dev machine:
- **Tiles** (`data/rail-tiles/`): 4,157 tiles z4–z12, 172 of them merged from two countries; **0.73 MB** of tile bytes (5.2 MB on an NTFS disk, as each small file takes a cluster), **0.61 MB** gzipped as one archive. z4–z7: 23 tiles, 34 KB.
- **Inputs** (`data/osm-rail/`, kept for the next build): Geofabrik extracts 779 MB (Austria) + 316 MB (Hungary) + 334 MB (Slovakia), Planetiler jar 89 MB.
- **Build time:** 72 s with the extracts on disk (three Planetiler runs of ~10–25 s each plus JVM starts, the merge a few seconds); downloading the extracts adds their transfer time.
- **Reused parts (#138, 2026-11-29):** the dev build keeps each country's Planetiler output in `data/rail-tiles-parts/` with a key of its inputs, and a rerun with none of them changed skips Planetiler: **18 s** instead of 32 s (the clean build from the rail-only extracts, same day). Of the 18 s, the merge took 3.3 s and the size in the script's last line 13 s (#166, below); since #166 the rerun takes **8.7 s** (merge 4.0 s, swap 0.1 s); the checks (hashing 15 MB of rail-only extracts) take under a second. A schema edit rebuilds all three parts, a missing part or key (an interrupted run) only that one. The tiles are the same: `diff -r` over the 4,277 files finds no difference between a clean build, one that reused all three parts and one that rebuilt Hungary's (#151), nor after a schema edit and its revert. The parts take 5.9 MB more on disk (cluster size).
- **Europe (#98, 2026-11-28):** built from the Geofabrik Europe extract (35.6 GB; 54 min to download at ~10 MB/s) with `RAIL_TILES_WORK=E:/TMP/osm-rail scripts/rail-tiles.sh europe`. **Tiles:** 87,920 z3–z12 (main lines from z3 since 2026-11-28; z3: 7 tiles, 25 KB), bounds -32.7,29.6 to 46.8,81.5; **14.9 MB** of tile bytes (107 MB on an NTFS disk), **12.4 MB** gzipped as one archive. z4–z7: 452 tiles, 0.70 MB. **Build time** from the full extract (since #141 the build reads the rail-only copy, see below): **85.0 min** with the extract on disk (2026-11-29): Planetiler 79.5 min (node pass 15.0 min, way pass 64.0 min, tiles under a minute; slowed by paging, as its 46 GB of memory-mapped node locations far exceed the 16 GB of RAM), the rest the size in the script's last line (#166, below). Before #145 Planetiler wrote into the work dir and the script then moved the 88k files from E: to C:, 9 min of the 77–82 min measured on 2026-11-28; since #145 it writes them next to `data/rail-tiles/` and that move is gone. The tiles did not change (#146): built from the same `europe.osm.pbf` of 2026-11-27 with the script before #145 (`bcb070a^1`, Planetiler 78.0 min) and after it, `diff -r` finds no difference over the 89,990 files. **Disk:** the extract plus Planetiler's temp files (46 GB node locations, ~5 GB multipolygon cache, 2 GB features), so about **90 GB** free in the work dir; Planetiler asked for 41 GB and refused to start with 35 GB free. The temp files are deleted after the build, the extract is kept.
- **Lines without timetable (#247, 2026-12-17):** the rail-only copies now keep the train routes with their members: dev area 16.5 MB merged instead of 15.4 MB (Austria 8.7 instead of 8.1 MB). `UntimedLinesExtract` on the dev area against the dev store: 1,041 routes, 106 uncovered, 3,026 ways in a 1.2 MB GeoJSON, a few seconds plus the backend's packaging; the `untimed` layer adds at most 0.45 KB to a dev tile. Europe and the world are not measured yet.
- **Lines without timetable in the network reach (#297, 2026-12-21):** `UntimedLinesExtract` on the planet's rail-only copy against the full store: 19 s, 2.3 GB of heap at its peak, 19,682 routes, 6,132 lines with 28,477 stops in a 4.1 MB `untimed-lines.json`. On the full data at `-Xmx3g` they add 18,822 stations, and the stop patterns grow from 66,467 (7.6 MB) to 75,065 (9.1 MB). From five big stations with 2 changes, live and theoretical results are identical to those without the lines; the network reach gains 414 to 1,375 stations and loses none.
- **Rail-only extract (#140, #141, 2026-11-29):** `scripts/rail-tiles.sh` now runs Planetiler on each extract's rail-only copy, which `scripts/rail-extract.sh` writes with osmium-tool 1.19.1 (`tags-filter … w/railway`). Built from the full and from the rail-only extract (Europe: the same `europe.osm.pbf` of 2026-11-27 for both), the tile folders are identical (`diff -r` over every tile and `metadata.json`: dev 4,276 files, Europe 89,990). Planetiler's `metadata.json` keeps the bounds and the `osmosis_replication_*` fields, as osmium keeps the header; only its `generator` changes, which Planetiler does not copy.

  | | Dev area | Europe |
  |---|---|---|
  | Rail-only extract | 15.4 MB from 1.43 GB (Austria 8.1, Hungary 3.9, Slovakia 3.5 MB), **10.5 s** | **240 MB** from 35.6 GB (0.7 %), **5.7 min** |
  | Build from the full extract | 61 s | **85.0 min** (Planetiler 79.5 min: node pass 15.0, way pass 64.0) |
  | Build from the rail-only extract | **28 s** | **50 s** since #166, 6.2 min before (Planetiler 45 s; 41 s on 2026-11-29: node pass 5 s, way pass 5 s) |
  | Planetiler's temp files | | **~1.3 GB** (node locations 960 MB, features 315 MB) instead of ~53 GB |

  - **Slow last line (#166, 2026-11-29):** the 5 min that the Europe build spent outside Planetiler were not the swap. `bash -x` prints a line only after its `$(…)` parts ran, so the `du -sh` in the script's summary line showed up as a gap after the `mv`; timed per step, the swap takes 0.1 s and deleting the old folder 1–22 s (dev or Europe). On Windows the first stat or open of each file that Java or Node just wrote waits a few ms (a fresh Node copy of the dev tiles: `du` 15 s at almost no CPU, then 0.3 s; the same copy made by Git Bash's `cp`: 0.3 s), so `du` over 88k fresh tiles took about 5 min. The script no longer prints the size. The wait moves to whatever opens the files first: a `diff -r` of the fresh Europe tiles took 8 min, and the first request for each tile served from the dev machine pays it once. Europe since: **50 s** in all (Planetiler 45 s, delete 1.1 s, swap 0.1 s, count 0.4 s); the tiles are identical (`diff -r` against the 2026-11-28 build from the full extract over 89,989 tiles, and against the dev tiles before #166).
  - With the rail-only copy written once per downloaded extract (5.7 min), a Europe build takes about 7 min from a fresh download instead of 85, and under a minute when the copy is up to date (#166).
  - **Disk:** the extract (35.6 GB) and its rail-only copy (0.24 GB) are kept; Planetiler asked for 280 MB and its temp files peak at about 1.3 GB, so about **37 GB** free in the work dir instead of 90 GB. The 46 GB memory-mapped node map, and the paging it caused on 16 GB of RAM, are gone.
- **`usage` tagging across countries (#98):** of the running track the schema draws (`railway=rail`/`narrow_gauge`, no `service`), the share of ways tagged `usage=main` or `branch` is 94–96 % in Serbia, Norway, Spain, Poland, Italy and Great Britain (z6 sample builds, counted per way); the rest rarely has `railway:traffic_mode` (under 1 %), so that tag would add nothing as a fallback. Italy tags many lines `branch` (40 %), so its z4–z5 view shows fewer lines than its z6 one. On the full data at z4 every country shows its main network (checked by eye: UK, Ireland, France, Spain, Portugal, Italy, Nordics, Baltics, Poland, the Balkans, Greece).
- **One PMTiles file (#173, 2026-11-29):** the tiles are one PMTiles v3 file, `data/rail-tiles.pmtiles`, with the tiles gzipped, instead of a folder of loose files; the backend sends them as stored. The dev area's three rail-only copies are merged with `osmium merge` (15.7 MB) and Planetiler runs once.

  | | Dev area | Europe |
  |---|---|---|
  | File | **0.90 MB**, 4,276 tiles (one file on disk) | **18.4 MB**, 89,989 tiles; was 14.9 MB of tile bytes in 88k files, 107 MB on an NTFS disk |
  | Build with the rail-only copies up to date | **7.6 s** (8.7 s before, with every part reused; 28 s clean) | **42 s** (50 s before) |

  Europe's tiles are the same, byte for byte once unzipped, as the folder built from the full extract on 2026-11-29 (all 89,989, each fetched from the running backend), and the file addresses no other tile. The dev area's 4,276 tiles are the same set as before; 4,145 are the same (4,102 byte for byte, 43 with the same features or line segments), and the other 131 are all tiles the old merge joined from two countries (of 174). Those drew the track at the borders twice, once from each country's extract: every segment only in the old tile lies within 1.2 px (9.6 of 4,096 units at 512 px) of a line in the new one, and every one only in the new tile within 1 px of the old, so the map shows the same rail. A rebuild moved over the file while 400 tile requests ran was served without a restart and without a failed request (Windows).
