# Running the asset API on a server

One Ubuntu 24.04 LTS server per environment (staging, production): the API as a JAR under systemd, Nginx in front
of it, TLS from Let's Encrypt, and PostgreSQL 16 that is never reachable from the internet. No Docker.

```
browser ──> Cloudflare Workers: <domain> (the owner app, its landing page at /) and console.<domain> (the platform
            console). Both call https://api.<domain>/api/v1 directly, cross-origin: nothing proxies /api/v1 for them.

internet ──443──> Nginx ─── api.<domain>  /api/v1/* proxied to the API
                                 │
                          127.0.0.1:8080  asset-api.service (user assetapi)
                                 │
                          PostgreSQL 16   local in staging, the provider's managed service in production
```

| File | Installed as |
|---|---|
| `setup-server.sh` | run once (safe to re-run) |
| `asset-api.service` | `/etc/systemd/system/asset-api.service` |
| `env.example` | `/etc/asset-api/env` (fill in; root, mode 600) |
| `nginx/conf.d/asset-common.conf` | `/etc/nginx/conf.d/` |
| `nginx/snippets/*.conf` | `/etc/nginx/snippets/` |
| `nginx/sites/*.conf.template` | `/etc/nginx/sites-available/` (names filled in), linked in `sites-enabled/` |
| `journald/asset.conf` | `/etc/systemd/journald.conf.d/` |
| `backup/asset-db-backup.{service,timer}` | `/etc/systemd/system/` |
| `backup/asset-db-backup.sh`, `asset-db-restore-test.sh` | `/usr/local/lib/asset-backup/` (root's) |
| `backup/backup.env.example` | `/etc/asset-api/backup.env` (fill in; root, mode 600) |
| `sudoers/asset-deploy` | `/etc/sudoers.d/asset-deploy` |

## Setting up a server

1. A server with Ubuntu 24.04 LTS, and a DNS record for `api.<domain>` pointing at it (production:
   `api.pointregister.com`; staging: e.g. `api.staging.<domain>`). The owner app (`<domain>`, with its landing page at
   `/`) and the console (`console.<domain>`) run on Cloudflare Workers, deployed from their own repositories.
   - Set `CLIENT_URL` in the env file to both apps' origins (`https://pointregister.com,https://console.pointregister.com`).
     A missing origin shows in the browser as a CORS error.
   - The owner app's refresh cookie keeps working cross-origin because `<domain>` and `api.<domain>` are the same
     site. Keep the apps on subdomains of the API's domain: on another domain, `SameSite=Strict` would stop the cookie.
   - Run `setup-server.sh` without `APP_DOMAIN`, `WWW_DOMAIN` and `STORAGE_ORIGINS`: it then sets up the API's site
     and certificate only. Give them only to serve the web app from this server too (self-hosting); a later run
     without them switches that site off.
2. A deploy account for CI, signing in with a key only:
   `adduser --disabled-password deploy`, then CI's public key in `/home/deploy/.ssh/authorized_keys`.
   Turn off password sign-in for SSH (`PasswordAuthentication no` in `/etc/ssh/sshd_config.d/`). SSH on a port other
   than 22: allow it in ufw before running the script, which allows only OpenSSH's port 22.
3. Copy this folder to the server and run `setup-server.sh` as root. The comment at the top of the script lists
   its settings. Running it accepts the Let's Encrypt Subscriber Agreement for the names it gets certificates for.

The script installs Temurin JDK 25 (Adoptium's apt repository), Nginx, certbot, ufw, the PostgreSQL 16 client,
rclone and age. With `INSTALL_POSTGRES=yes` (staging) it also installs PostgreSQL 16, which listens on localhost only.

Then it does the following:
- **ufw:** allows only ports 22, 80 and 443.
- **journald:** keeps the journal across reboots, up to 2 GB and 30 days.
- **Units:** installs the units above and creates the `assetapi` and `assetbackup` system accounts.
- **Certificates:** gets them with certbot in webroot mode, so certbot never edits the Nginx files.
  `certbot.timer` renews them, and a deploy hook reloads Nginx after each renewal.

## After the script

1. **Database (staging, local PostgreSQL):** create the roles and the database once:
   `sudo -u postgres psql -v owner_pw="'...'" -v app_pw="'...'" -v platform_pw="'...'" -v readonly_pw="'...'" -f scripts/db/create-roles.sql`.
   In production, create the same roles on the managed database. It must allow connections from this server only
   (the provider's firewall or private network).
2. **`/etc/asset-api/env`:** every key in `env.example`. Set `SPRING_PROFILES_ACTIVE=staging` on the staging
   server; the unit defaults to `prod`. Generate the JWT key there (`openssl genpkey ...`), never on a laptop.
3. **Backups:**
   - `age-keygen -o asset-backup.key` on an operator's machine, not the server. Put the public key
     (`age1...`) in `AGE_RECIPIENT`, and store the private key offline in two places (password manager and a
     sealed copy). Without it no backup can be read.
   - `/etc/asset-api/backup.pgpass`: `host:5432:asset:asset_readonly:<password>`.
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

Each server has a GitHub environment (Settings > Environments) named `staging` or `production`, holding the same
names with its own values:

| Name | Kind | Value |
|---|---|---|
| `DEPLOY_HOST` | variable | the server's address |
| `DEPLOY_USER` | variable | the CI account (`deploy`), key only, with `deploy/sudoers/asset-deploy` |
| `DEPLOY_HOST_KEY` | variable | `ssh-keyscan -t ed25519 <host>`, checked against the server's own key (`ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` on the server) |
| `DEPLOY_PORT` | variable | optional, the SSH port when it is not 22 |
| `DEPLOY_SSH_KEY` | secret | the private key made for this environment; its public half is in the CI account's `authorized_keys` |

Give `production` required reviewers and limit its deployment refs to tags `v*`. Use a separate key for each
environment. Staging and production are separate servers: each runs one `asset-api` on 127.0.0.1:8080.

## Releases and rollback

**The API:**
- CI copies the JAR as `asset-api.jar.new` and keeps the running one as `asset-api.jar.prev`.
- It then restarts the service and waits up to two minutes for `/actuator/health`. If the API does not come up, it
  puts the previous JAR back.
- Flyway migrations run at start-up and only move forward, so a rollback JAR must work with the newer schema.
  Migrations are written to allow that: add first, remove a release later.
- To roll back by hand: `cd /opt/asset-api && cp asset-api.jar.prev asset-api.jar && sudo systemctl restart asset-api`.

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
- `/var/log/nginx/asset-{api,app}.access.log`, rotated by Ubuntu's logrotate. Each line has the request id the API
  logs as `requestId`.
- No client address and no query string, since query strings carry signed links and invitation tokens.
- The error logs (`asset-{api,app}.error.log`, at `warn`) do carry the client address and the request line when the
  API cannot be reached. Rate-limit rejections are logged at `info`, so they stay out. Keep these logs short-lived
  (Ubuntu's logrotate keeps 14 days).

**Backups:** `journalctl -u asset-db-backup`. `/var/backups/asset/last-success` holds the time of the last good run;
alert when it is more than 26 hours old.

## Backups and restore

**Production:**
- The provider's daily backups with point-in-time recovery (turn it on, 7 days or more).
- Plus the nightly `pg_dump` below, so a copy exists outside the provider.

**Staging and production:** `asset-db-backup.timer` runs at 01:30 UTC every night. Each run does the following:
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
