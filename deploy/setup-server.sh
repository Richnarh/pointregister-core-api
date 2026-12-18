#!/usr/bin/env bash
# One-time (and safe to re-run) set-up of an asset server: Ubuntu 24.04 LTS, Temurin JDK 25, Nginx, certbot (Let's
# Encrypt), ufw (ports 22, 80 and 443 only), journald limits, the API's systemd unit and the nightly backup.
#
# Run as root from a copy of this deploy/ folder on the server, with the DNS records of its names already pointing
# at it. With the web apps on Cloudflare Workers (the usual set-up), only the API's name points here: leave
# APP_DOMAIN, WWW_DOMAIN and STORAGE_ORIGINS out.
#
#   sudo API_DOMAIN=api.staging.pointregister.com CERT_EMAIL=ops@pointregister.com DEPLOY_USER=deploy \
#        INSTALL_POSTGRES=yes ./setup-server.sh
#
# Serving the web app from this server as well (self-hosting):
#
#   sudo APP_DOMAIN=staging.pointregister.com API_DOMAIN=api.staging.pointregister.com \
#        CERT_EMAIL=ops@pointregister.com DEPLOY_USER=deploy \
#        STORAGE_ORIGINS="https://ik.imagekit.io https://upload.imagekit.io" \
#        INSTALL_POSTGRES=yes ./setup-server.sh
#
#   API_DOMAIN              the API's name: api.pointregister.com in production
#   APP_DOMAIN              optional: the web app's name (with its landing page), when this server serves it. Left
#                           out, no web app site, certificate or release folder is set up, and one set up before is
#                           switched off (its files and certificate stay)
#   WWW_DOMAIN              optional, with APP_DOMAIN only: a name redirected to APP_DOMAIN, on APP_DOMAIN's
#                           certificate
#   CERT_EMAIL              Let's Encrypt's expiry notices go here. Running this script accepts the Let's Encrypt
#                           Subscriber Agreement (https://letsencrypt.org/repository/) for these names.
#   DEPLOY_USER             the existing account CI signs in as (its SSH key already in ~/.ssh/authorized_keys)
#   STORAGE_ORIGINS         with APP_DOMAIN only (the web app's CSP): the ImageKit, R2 or S3 origins the browser
#                           uploads to and loads images from (space-separated)
#   INSTALL_POSTGRES        yes: a local PostgreSQL 16 listening on localhost only (staging). Production uses the
#                           provider's managed PostgreSQL 16 with point-in-time recovery: leave it out.
#
# It does not write secrets: fill in /etc/asset-api/env, backup.env, backup.pgpass and rclone.conf afterwards
# (deploy/README.md, "After the script").
set -Eeuo pipefail
trap 'echo "setup-server.sh failed at line ${LINENO}" >&2' ERR

: "${API_DOMAIN:?set API_DOMAIN}" "${CERT_EMAIL:?set CERT_EMAIL}" "${DEPLOY_USER:?set DEPLOY_USER}"
APP_DOMAIN="${APP_DOMAIN:-}"
WWW_DOMAIN="${WWW_DOMAIN:-}"
STORAGE_ORIGINS="${STORAGE_ORIGINS:-}"
INSTALL_POSTGRES="${INSTALL_POSTGRES:-no}"
if [[ -n "${APP_DOMAIN}" ]]; then
    [[ -n "${STORAGE_ORIGINS}" ]] || { echo "set STORAGE_ORIGINS (the ImageKit, R2 or S3 origins the web app's CSP lets the browser reach)" >&2; exit 1; }
else
    [[ -z "${WWW_DOMAIN}" ]] || { echo "WWW_DOMAIN redirects to APP_DOMAIN: set APP_DOMAIN too, or leave both out" >&2; exit 1; }
fi
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

[[ "$(id -u)" -eq 0 ]] || { echo "run as root (sudo)" >&2; exit 1; }
. /etc/os-release
[[ "${ID}" == "ubuntu" && "${VERSION_ID}" == "24.04" ]] || { echo "expects Ubuntu 24.04, found ${PRETTY_NAME}" >&2; exit 1; }
id "${DEPLOY_USER}" >/dev/null 2>&1 || { echo "user ${DEPLOY_USER} does not exist: create it and add CI's SSH key first" >&2; exit 1; }
for name in ${APP_DOMAIN} "${API_DOMAIN}" ${WWW_DOMAIN}; do
    [[ "${name}" =~ ^[A-Za-z0-9.-]+$ ]] || { echo "not a host name: ${name}" >&2; exit 1; }
done
for origin in ${STORAGE_ORIGINS}; do
    [[ "${origin}" =~ ^https://[A-Za-z0-9.*-]+(:[0-9]+)?$ ]] || { echo "not an https origin: ${origin}" >&2; exit 1; }
done

step() { echo; echo "== $*"; }

# Fills @NAME@ placeholders; the values were checked above, so they hold no sed metacharacters
render() {
    sed -e "s|@APP_DOMAIN@|${APP_DOMAIN}|g" \
        -e "s|@API_DOMAIN@|${API_DOMAIN}|g" \
        -e "s|@WWW_DOMAIN@|${WWW_DOMAIN}|g" \
        -e "s|@API_ORIGIN@|https://${API_DOMAIN}|g" \
        -e "s|@STORAGE_ORIGINS@|${STORAGE_ORIGINS}|g" \
        -e "s|@DEPLOY_USER@|${DEPLOY_USER}|g" "$1"
}

step "Packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -q
apt-get install -y -q ca-certificates curl gnupg nginx certbot ufw postgresql-client-16 rclone age unattended-upgrades

step "Temurin JDK 25 (Adoptium apt repository)"
install -d -m 0755 /etc/apt/keyrings
curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public -o /etc/apt/keyrings/adoptium.asc
echo "deb [signed-by=/etc/apt/keyrings/adoptium.asc] https://packages.adoptium.net/artifactory/deb ${VERSION_CODENAME} main" \
    > /etc/apt/sources.list.d/adoptium.list
apt-get update -q
apt-get install -y -q temurin-25-jdk
java -version

if [[ "${INSTALL_POSTGRES}" == "yes" ]]; then
    step "PostgreSQL 16 (localhost only)"
    apt-get install -y -q postgresql-16
    # Ubuntu's default is listen_addresses = 'localhost'; make sure nobody changed it
    grep -Eq "^\s*listen_addresses\s*=\s*'(\*|0\.0\.0\.0)'" /etc/postgresql/16/main/postgresql.conf \
        && { echo "PostgreSQL listens on every address: set listen_addresses = 'localhost'" >&2; exit 1; }
    echo "Create the roles and database once: sudo -u postgres psql -v owner_pw=... -f scripts/db/create-roles.sql"
fi

step "Firewall: 22, 80 and 443 only"
ufw default deny incoming
ufw default allow outgoing
# OpenSSH's profile is port 22: with SSH on another port, allow that port first, or the next sign-in is locked out
ufw allow OpenSSH
ufw allow 80/tcp
ufw allow 443/tcp
ufw --force enable
ufw status verbose

step "Accounts and directories"
id assetapi >/dev/null 2>&1 || useradd --system --home-dir /opt/asset-api --no-create-home --shell /usr/sbin/nologin assetapi
id assetbackup >/dev/null 2>&1 || useradd --system --home-dir /var/lib/asset-db-backup --no-create-home --shell /usr/sbin/nologin assetbackup
# /opt/asset-api: the JAR (CI copies it as the deploy user) and the previous one for a rollback, nothing else: the
# deploy user owns it, so nothing that runs as another account may live there
install -d -m 0750 -o "${DEPLOY_USER}" -g assetapi /opt/asset-api
# the backup scripts: root's, so neither the deploy user nor assetbackup can change what the timer runs
install -d -m 0755 -o root -g root /usr/local/lib/asset-backup
# secrets: each file mode 600; the folder can be passed through but not listed
install -d -m 0711 -o root -g root /etc/asset-api
install -d -m 0700 -o assetbackup -g assetbackup /var/backups/asset
# the web app's releases, when this server serves it (the deploy user switches the `current` link)
if [[ -n "${APP_DOMAIN}" ]]; then
    install -d -m 0755 -o "${DEPLOY_USER}" -g "${DEPLOY_USER}" /var/www/asset-app /var/www/asset-app/releases
fi
install -d -m 0755 -o root -g root /var/www/letsencrypt

if [[ ! -f /etc/asset-api/env ]]; then
    install -m 0600 -o root -g root "${HERE}/env.example" /etc/asset-api/env
    echo "Wrote /etc/asset-api/env from env.example: fill it in before the first start"
fi

step "journald: persistent, 2 GB, 30 days"
install -d -m 0755 /etc/systemd/journald.conf.d
install -m 0644 "${HERE}/journald/asset.conf" /etc/systemd/journald.conf.d/asset.conf
systemctl restart systemd-journald

step "API service"
install -m 0644 "${HERE}/asset-api.service" /etc/systemd/system/asset-api.service
sudoers_tmp="$(mktemp)"
render "${HERE}/sudoers/asset-deploy" > "${sudoers_tmp}"
visudo -cf "${sudoers_tmp}"
install -m 0440 -o root -g root "${sudoers_tmp}" /etc/sudoers.d/asset-deploy
rm -f -- "${sudoers_tmp}"
systemctl daemon-reload
systemctl enable asset-api
[[ -f /opt/asset-api/asset-api.jar ]] || echo "No JAR yet: the first CI deploy (or scp) puts /opt/asset-api/asset-api.jar in place"

step "Nginx, port 80 first (certificates do not exist yet)"
install -m 0644 "${HERE}/nginx/conf.d/asset-common.conf" /etc/nginx/conf.d/asset-common.conf
for f in asset-tls asset-headers asset-proxy asset-api-locations; do
    install -m 0644 "${HERE}/nginx/snippets/${f}.conf" "/etc/nginx/snippets/${f}.conf"
done
rm -f /etc/nginx/sites-enabled/default
render "${HERE}/nginx/sites/asset-http.conf.template" > /etc/nginx/sites-available/asset-http.conf
ln -sfn /etc/nginx/sites-available/asset-http.conf /etc/nginx/sites-enabled/asset-http.conf
nginx -t
systemctl reload nginx || systemctl start nginx

step "TLS certificates (Let's Encrypt, webroot)"
for name in ${APP_DOMAIN} "${API_DOMAIN}"; do
    extra=()
    # the www name shares the app's certificate (--expand adds it to one issued before)
    [[ "${name}" == "${APP_DOMAIN}" && -n "${WWW_DOMAIN}" ]] && extra=(-d "${WWW_DOMAIN}" --expand)
    certbot certonly --webroot -w /var/www/letsencrypt --cert-name "${name}" -d "${name}" "${extra[@]}" \
        --email "${CERT_EMAIL}" --agree-tos --no-eff-email --non-interactive --keep-until-expiring
done
install -d -m 0755 /etc/letsencrypt/renewal-hooks/deploy
printf '#!/bin/sh\n# reload Nginx after certbot renews a certificate\nsystemctl reload nginx\n' \
    > /etc/letsencrypt/renewal-hooks/deploy/reload-nginx
chmod 0755 /etc/letsencrypt/renewal-hooks/deploy/reload-nginx
systemctl enable --now certbot.timer
certbot renew --dry-run

step "Nginx, HTTPS sites"
sites=(asset-api)
if [[ -n "${APP_DOMAIN}" ]]; then
    sites+=(asset-app)
else
    # the web app is served elsewhere (Cloudflare Workers): a site enabled by an earlier run is switched off
    rm -f /etc/nginx/sites-enabled/asset-app.conf
fi
for site in "${sites[@]}"; do
    render "${HERE}/nginx/sites/${site}.conf.template" > "/etc/nginx/sites-available/${site}.conf"
    ln -sfn "/etc/nginx/sites-available/${site}.conf" "/etc/nginx/sites-enabled/${site}.conf"
done
if [[ -n "${WWW_DOMAIN}" ]]; then
    render "${HERE}/nginx/sites/asset-www.conf.template" > /etc/nginx/sites-available/asset-www.conf
    ln -sfn /etc/nginx/sites-available/asset-www.conf /etc/nginx/sites-enabled/asset-www.conf
else
    rm -f /etc/nginx/sites-enabled/asset-www.conf
fi
nginx -t
systemctl reload nginx

step "Nightly backup"
install -m 0755 -o root -g root "${HERE}/backup/asset-db-backup.sh" /usr/local/lib/asset-backup/asset-db-backup.sh
install -m 0755 -o root -g root "${HERE}/backup/asset-db-restore-test.sh" /usr/local/lib/asset-backup/asset-db-restore-test.sh
install -m 0644 "${HERE}/backup/asset-db-backup.service" /etc/systemd/system/asset-db-backup.service
install -m 0644 "${HERE}/backup/asset-db-backup.timer" /etc/systemd/system/asset-db-backup.timer
if [[ ! -f /etc/asset-api/backup.env ]]; then
    install -m 0600 -o root -g root "${HERE}/backup/backup.env.example" /etc/asset-api/backup.env
    echo "Wrote /etc/asset-api/backup.env from the example: fill it in"
fi
for f in backup.pgpass rclone.conf; do
    [[ -f "/etc/asset-api/${f}" ]] || install -m 0600 -o assetbackup -g assetbackup /dev/null "/etc/asset-api/${f}"
done
systemctl daemon-reload
systemctl enable --now asset-db-backup.timer

step "Done"
echo "Next: deploy/README.md, \"After the script\" (secrets, first start, first backup and restore test)."
