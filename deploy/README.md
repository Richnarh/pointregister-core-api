# Running the asset API on a server

Ubuntu 24.04 LTS: the API as a JAR under systemd, Nginx in front of it, TLS from Let's Encrypt, and PostgreSQL 16
that is never reachable from the internet. No Docker. Staging and production are separate instances, which may
share one server or have one each:

| | production | staging |
|---|---|---|
| Name | `api.<domain>` | `api-staging.<domain>` |
| Service | `asset-api` on 127.0.0.1:8081 | `asset-api-staging` on 127.0.0.1:8082 |
| JAR | `/opt/asset-api/` | `/opt/asset-api-staging/` |
| Settings | `/etc/asset-api/env` | `/etc/asset-api-staging/env` |
| Logs | `journalctl -u asset-api`, `/var/log/asset-api/` | `journalctl -u asset-api-staging`, `/var/log/asset-api-staging/` |
| Database | `asset` | `asset_staging` (same PostgreSQL server and port, `DB_HOST`) |
| CI account | `deploy` | `deploy-staging` |
| Nightly backup | yes | no |

On a shared server staging takes memory and CPU from production (each JVM up to 1 GB of heap): give the server at
least 4 GB.

```
browser ──> Cloudflare Workers: <domain> (the owner app, its landing page at /) and console.<domain> (the platform
            console). Both call https://api.<domain>/api/v1 directly, cross-origin: nothing proxies /api/v1 for them.

internet ──443──> Nginx ─── api.<domain>  /api/v1/* proxied to the API
                                 │
                  └─ api-staging.<domain>  the same, for staging
                                 │
                          127.0.0.1:8081  asset-api.service, 127.0.0.1:8082 asset-api-staging.service (user assetapi)
                                 │
                          PostgreSQL 16   DB_HOST:5432 (databases asset and asset_staging), over TLS when remote
```

| File | Installed as |
|---|---|
| `setup-server.sh` | run once (safe to re-run) |
| `asset-api.service` | `/etc/systemd/system/asset-api.service` or `asset-api-staging.service` (names filled in) |
| `env.example` | `/etc/asset-api/env` or `/etc/asset-api-staging/env` (fill in; root, mode 600) |
| `nginx/conf.d/asset-common.conf` | `/etc/nginx/conf.d/` |
| `nginx/snippets/*.conf` | `/etc/nginx/snippets/` |
| `nginx/sites/asset-api-http.conf.template` + `asset-api.conf.template` | one file per API, named after its domain: `/etc/nginx/sites-available/api.pointregister.com` (production) or `api-staging.pointregister.com` (staging), linked under the same name in `sites-enabled/`. A run rewrites only its own instance's file and removes that instance's sites of the older layout (`asset-api.conf`, `asset-http.conf`, `asset-default.conf`, … for production; `asset-api-staging.conf`, `asset-http-staging.conf` for staging); any other enabled site naming the same domain is switched off (a hand-made file kept in `/root/nginx-old-<date>/`) |
| `nginx/sites/asset-app-http`, `asset-app`, `asset-www` templates | one file named after the web app's domain (`/etc/nginx/sites-available/pointregister.com`), only when this server serves the web app (`APP_DOMAIN`) |
| `journald/asset.conf` | `/etc/systemd/journald.conf.d/` |
| `backup/asset-db-backup.{service,timer}` | `/etc/systemd/system/` |
| `backup/asset-db-backup.sh`, `asset-db-restore-test.sh` | `/usr/local/lib/asset-backup/` (root's) |
| `backup/backup.env.example` | `/etc/asset-api/backup.env` (fill in; root, mode 600) |
| `sudoers/asset-deploy` | `/etc/sudoers.d/asset-deploy` or `asset-deploy-staging` |

## Setting up a server

1. A server with Ubuntu 24.04 LTS, and a DNS record for `api.<domain>` pointing at it (production:
   `api.pointregister.com`; staging: e.g. `api-staging.<domain>`). The owner app (`<domain>`, with its landing page at
   `/`) and the console (`console.<domain>`) run on Cloudflare Workers, deployed from their own repositories.
   - Set `CLIENT_URL` in the env file to both apps' origins (`https://pointregister.com,https://console.pointregister.com`).
     A missing origin shows in the browser as a CORS error.
   - The owner app's refresh cookie keeps working cross-origin because `<domain>` and `api.<domain>` are the same
     site. Keep the apps on subdomains of the API's domain: on another domain, `SameSite=Strict` would stop the cookie.
   - Run `setup-server.sh` without `APP_DOMAIN`, `WWW_DOMAIN` and `STORAGE_ORIGINS`: it then sets up the API's site
     and certificate only. Give them only to serve the web app from this server too (self-hosting); a later run
     without them switches that site off.
2. A deploy account for CI per instance, signing in with a key only: `adduser --disabled-password deploy` (and
   `deploy-staging`), then that environment's public key in its `~/.ssh/authorized_keys`. Separate accounts keep the
   staging key away from production's JAR.
   Turn off password sign-in for SSH (`PasswordAuthentication no` in `/etc/ssh/sshd_config.d/`). SSH on a port other
   than 22: allow it in ufw before running the script, which allows only OpenSSH's port 22.
3. Copy this folder to the server and run `setup-server.sh` as root, once per instance (`INSTANCE=staging` and
   `INSTANCE=production`, in either order on a new server; on a server set up by an older version of the script,
   production first). The comment at the top of the script lists its settings. Running it accepts the Let's
   Encrypt Subscriber Agreement for the names it gets certificates for.

The script installs Temurin JDK 25 (Adoptium's apt repository), Nginx, certbot, ufw, the PostgreSQL 16 client,
rclone and age. With `INSTALL_POSTGRES=yes` (no `DB_HOST`) it also installs PostgreSQL 16 here, listening on
localhost only.

**Both databases on one PostgreSQL server:** the migrations name the roles (`asset_owner`, `asset_app`,
`asset_platform`, `asset_readonly`), and roles belong to the server, so staging and production share them and their
passwords. Anyone holding staging's settings can therefore reach production's database. For separate passwords, put
staging on another PostgreSQL server or a second cluster on another port.

Then it does the following:
- **ufw:** allows only ports 22, 80 and 443.
- **journald:** keeps the journal across reboots, up to 2 GB and 30 days.
- **Units:** installs the units above and creates the `assetapi` and `assetbackup` system accounts.
- **Certificates:** gets them with certbot in webroot mode, so certbot never edits the Nginx files.
  `certbot.timer` renews them, and a deploy hook reloads Nginx after each renewal.

## After the script

1. **Database:** on the database server, as a superuser, once per instance. The first run creates the roles with
   these passwords; the second only adds its database:
   `psql -v db=asset -v owner_pw="'...'" -v app_pw="'...'" -v platform_pw="'...'" -v readonly_pw="'...'" -f scripts/db/create-roles.sql`,
   then the same with `-v db=asset_staging`. The database server must accept port 5432 from this server only (its
   firewall, and `pg_hba.conf` lines `hostssl asset,asset_staging asset_owner,asset_app,asset_platform,asset_readonly <this server>/32 scram-sha-256`).
2. **`/etc/asset-api/env`** (and `/etc/asset-api-staging/env`): every key in `env.example`. The script already set
   the instance's `SPRING_PROFILES_ACTIVE` and `DB_URL` (host, database, TLS). Both files use the same database
   passwords. In staging's file also change
   `APP_WEB_URL`, `CLIENT_URL` and `STORAGE_IMAGEKIT_FOLDER` to staging's, or its emails link to production. Generate each JWT key there
   (`openssl genpkey ...`), never on a laptop, and never share one between the instances.
3. **Backups (production):**
   - `age-keygen -o asset-backup.key` on an operator's machine, not the server. Put the public key
     (`age1...`) in `AGE_RECIPIENT`, and store the private key offline in two places (password manager and a
     sealed copy). Without it no backup can be read.
   - `/etc/asset-api/backup.pgpass`: `<DB_HOST>:5432:asset:asset_readonly:<password>`.
   - `/etc/asset-api/rclone.conf`: a remote named as in `OFFSITE`, at another provider or region than the
     database, with `no_check_bucket = true`. Its key may put and read objects in that bucket but not delete
     them, and the bucket's lifecycle rule keeps 35 days.
   - Run one now with `sudo systemctl start asset-db-backup`, then `journalctl -u asset-db-backup`.
4. **First release:** set up the server's GitHub environment (below), then push to `main` (staging) or push a
   version tag (production). Or copy the JAR to `/opt/asset-api/asset-api.jar` and `sudo systemctl start asset-api`.
5. **Check it from outside:**
   - `curl -I https://api.<domain>/api/v1/actuator/health` shows `Strict-Transport-Security`,
     `Content-Security-Policy`, `X-Frame-Options: DENY` and `Referrer-Policy`.
   - `curl -I http://api.<domain>/` redirects to HTTPS.
   - `nmap -Pn <server>` shows only 22, 80 and 443 open.
   - An SSL Labs test of both names grades A or better.

## Deploying with GitHub Actions

`.github/workflows/api.yml` builds and tests every push and pull request, then `deploy.yml` deploys the JAR:
- **Staging:** every push to `main`.
- **Production:** a version tag on a commit of `main` (`git tag v1.4.0 && git push origin v1.4.0`), after a
  reviewer of the `production` environment approves the run. A tag on another branch fails the build.
- **By hand:** Actions > API > Run workflow, choosing the environment. For production, pick a tag as the ref.

Each instance has a GitHub environment (Settings > Environments) named `staging` or `production`, holding the same
names with its own values (the deploy picks the service and port from the environment's name):

| Name | Kind | Value |
|---|---|---|
| `DEPLOY_HOST` | variable | the server's address |
| `DEPLOY_USER` | variable | the instance's CI account (`deploy`, `deploy-staging`), key only |
| `DEPLOY_HOST_KEY` | variable | `ssh-keyscan -t ed25519 <host>`, checked against the server's own key (`ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` on the server) |
| `DEPLOY_PORT` | variable | optional, the SSH port when it is not 22 |
| `DEPLOY_SSH_KEY` | secret | the private key made for this environment; its public half is in the CI account's `authorized_keys` |

Give `production` required reviewers and limit its deployment refs to tags `v*`. Use a separate key for each
environment. On a shared server both environments have the same `DEPLOY_HOST` and `DEPLOY_HOST_KEY`.

## Releases and rollback

**The API:**
- CI copies the JAR as `asset-api.jar.new` and keeps the running one as `asset-api.jar.prev`.
- It then restarts the service and waits up to two minutes for `/actuator/health`. If the API does not come up, it
  puts the previous JAR back.
- Flyway migrations run at start-up and only move forward, so a rollback JAR must work with the newer schema.
  Migrations are written to allow that: add first, remove a release later.
- To roll back by hand: `cd /opt/asset-api && cp asset-api.jar.prev asset-api.jar && sudo systemctl restart asset-api`
  (staging: `/opt/asset-api-staging`, `asset-api-staging`).

**The web app (self-hosted only; on Cloudflare Workers, its repository deploys it):**
- Each build goes into `/var/www/asset-app/releases/<id>/` (`ng build`'s output, with its `browser/` folder).
- Release it by pointing the link at it: `ln -sfn releases/<id> /var/www/asset-app/current`. Roll back by pointing
  the link back.
- `index.html` and the other files without a content hash (`theme-init.js`, `config.json`) are revalidated on every
  load; files with a content hash are cached for a year.
- `config.json` (the API URL and the Google and Apple client ids) is the environment's, not the build's: write it
  into each release before switching (`releases/<id>/browser/config.json`). The repository's copy is ignored by Git
  and points at localhost.
- A tab still open on the old release asks for its old chunks when it opens a lazy route, and gets 404 after the
  switch. Reload the page; to avoid it, copy the previous release's hashed files into the new one before switching.

## Cloudflare's proxy in front of the API

The API names may sit behind Cloudflare's proxy (the orange cloud) for its DDoS protection:

- **SSL/TLS mode: Full (strict).** The server has its own Let's Encrypt certificate. Never Flexible: Nginx sends plain
  HTTP to HTTPS, so Flexible loops.
- **Names one level deep.** Cloudflare's free certificate covers `<domain>` and `*.<domain>`: `api.<domain>` and
  `api-staging.<domain>` work through the proxy, `api.staging.<domain>` fails the TLS handshake at Cloudflare (it needs
  Advanced Certificate Manager, or DNS only). Renaming an instance: run setup-server.sh again with the new
  `API_DOMAIN` (it rewrites the instance's sites and gets the new certificate), then remove the old name's certificate
  (`sudo certbot delete --cert-name <old name>`) before its DNS record goes, or its renewals fail.
- **The client's address.** `snippets/asset-cloudflare.conf` (included in the asset sites) takes `CF-Connecting-IP` as
  the address when the connection comes from Cloudflare's ranges, so Nginx's flood guard and the API's limits, sessions
  and audit log see the person. Its list of ranges is from https://www.cloudflare.com/ips/: compare it now and then;
  after a change, copy the file to `/etc/nginx/snippets/` and reload Nginx.
- Certificate renewal works through the proxy: Let's Encrypt's check reaches the server on port 80, or on 443 when
  Cloudflare's "Always Use HTTPS" redirects it (the API site serves `/.well-known/acme-challenge/` too).
- The proxy protects only if attackers cannot go around it to the server's own address. Once both names are proxied,
  let ports 80 and 443 in from Cloudflare's ranges only (ufw), keeping SSH open.

## Headers (Nginx)

Both sites send the following:
- `Strict-Transport-Security: max-age=63072000; includeSubDomains`. It is not preloaded, since preloading is a
  one-way choice for the whole domain.
- `X-Content-Type-Options: nosniff`
- `X-Frame-Options: DENY`
- `Cross-Origin-Resource-Policy: same-site`
- Their own `Content-Security-Policy`, `Referrer-Policy` and `Permissions-Policy`.

Spring Security's copies of these headers are removed, so each header appears once.

**`api.<domain>`:**
- CSP `default-src 'none'; frame-ancestors 'none'`. Swagger UI, which exists in staging only, gets a CSP that lets
  it run.
- `Referrer-Policy: no-referrer`.
- `/actuator/*` other than `health` is not served.
- Bodies are limited to 2 MB; files go straight to R2 or S3 through pre-signed links.

**`<domain>`:**
- `/` is the prerendered landing page (`index.html`); every other route loads the app (`index.csr.html`).
- Frames: the app's own pages (the developer docs' API reference), the Google and Apple sign-in, and Google Maps
  (`www.google.com`, the landing page's map). Only the site itself may frame it.
- Scripts come only from the site itself and the Google and Apple sign-in libraries; no inline script runs.
- Styles may be inline (Angular's component styles).
- Images and uploads may also use the object storage origins (`STORAGE_ORIGINS`; ImageKit:
  `https://ik.imagekit.io https://upload.imagekit.io`).
- `Referrer-Policy: strict-origin-when-cross-origin`, because Google's button needs the origin.
- `Cross-Origin-Opener-Policy: same-origin-allow-popups`, for the sign-in pop-ups.

The web app's build must therefore have no inline `<script>` and no `onload=` attribute:
- the theme script in `index.html` lives in its own file;
- `inlineCritical` is off in the production build.

**Client addresses:**
- Nginx overwrites `X-Forwarded-For` with the real client address.
- The API listens on 127.0.0.1 and believes that header from 127.0.0.1 only
  (`server.tomcat.remoteip.internal-proxies`). Rate limits, sessions and the audit log therefore see the client.
- A client cannot spoof the header, and the API cannot be reached past Nginx.

## Logs

**The API:**
- `journalctl -u asset-api`. Lines carry their level, so `journalctl -u asset-api -p warning --since today` works.
- Its JSON log is `/var/log/asset-api/asset-api.json`: one object per line with `requestId`, `orgId` and `userId`,
  rotated daily and at 100 MB.

**Nginx:**
- `/var/log/nginx/asset-{api,api-staging,app}.access.log`, rotated by Ubuntu's logrotate. Each line has the request id the API
  logs as `requestId`.
- No client address and no query string, since query strings carry signed links and invitation tokens.
- The error logs (`asset-{api,api-staging,app}.error.log`, at `warn`) do carry the client address and the request line when the
  API cannot be reached. Rate-limit rejections are logged at `info`, so they stay out. Keep these logs short-lived
  (Ubuntu's logrotate keeps 14 days).

**Backups:** `journalctl -u asset-db-backup`. `/var/backups/asset/last-success` holds the time of the last good run;
alert when it is more than 26 hours old.

## Backups and restore

**Production:**
- The provider's daily backups with point-in-time recovery (turn it on, 7 days or more).
- Plus the nightly `pg_dump` below, so a copy exists outside the provider.

**Production:** `asset-db-backup.timer` runs at 01:30 UTC every night. Each run does the following:
1. `pg_dump` as `asset_readonly`. That role reads every table and sequence, bypasses row-level security, and
   cannot write.
2. Checks that the archive reads back.
3. Encrypts it with age. The clear dump exists only while the run lasts (in `/var/backups/asset`, mode 700) and is
   deleted when it ends, failed or not.
4. Copies it and its checksum off-site with rclone, which verifies the upload.
5. Keeps 7 days on the server.

**Restore test, every quarter (and after any change to the database or the backup):**
1. Download a recent backup from the off-site copy and check it: `sha256sum -c <file>.sha256`.
2. On a scratch PostgreSQL 16, where you are a superuser (never the live server's databases), run
   `AGE_IDENTITY=asset-backup.key PGHOST=... PGUSER=postgres /usr/local/lib/asset-backup/asset-db-restore-test.sh <file>`.
   It refuses a server that has a database named `asset` unless `ALLOW_LIVE_CLUSTER=1`, and creates the asset roles
   (NOLOGIN) if they are missing, since the policies name them.
   It restores into a new database, prints the last migration, row counts and the newest audit entry, and reports
   how long it took.
3. Record the date, the backup, the time taken and the counts in the operations log.

**A real restore:**
- **Production:** use the provider's point-in-time recovery first.
- **From a dump:** stop the API, then restore into a new database (`CREATE DATABASE asset_new OWNER asset_owner`):
  `pg_restore --exit-on-error --dbname=asset_new <file>`. Point `DB_URL` at it and start the API.
  - **Who restores:** `asset_owner` (or a superuser). pg_dump turns row-level security on only after the data, so
    the owner can load it. `asset_app` and `asset_readonly` cannot.
  - **Afterwards:** check the counts as in the restore test, as a role that bypasses row-level security. The owner
    sees no rows, because the tables FORCE it.
