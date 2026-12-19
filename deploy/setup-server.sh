#!/usr/bin/env bash
# One-time (and safe to re-run) set-up of an asset server: Ubuntu 24.04 LTS, Temurin JDK 25, Nginx, certbot (Let's
# Encrypt), ufw (ports 22, 80 and 443 only), journald limits, one API instance's systemd unit, and (production) the
# nightly backup.
#
# Each run sets up one instance; staging and production may share a server (run it once for each):
#   production  asset-api.service on 127.0.0.1:8081, /opt/asset-api, /etc/asset-api/env, database "asset", the
#               nightly backup
#   staging     asset-api-staging.service on 127.0.0.1:8082, /opt/asset-api-staging, /etc/asset-api-staging/env,
#               database "asset_staging", no backup
# Both databases are on one PostgreSQL server (DB_HOST, port 5432). The roles are the server's, so the two
# instances share them and their passwords: only the database name keeps them apart.
#
# Run as root from a copy of this deploy/ folder on the server, with the DNS records of the instance's names already
# pointing at it. With the web apps on Cloudflare Workers (the usual set-up), only the API's name points here:
# leave APP_DOMAIN, WWW_DOMAIN and STORAGE_ORIGINS out.
#
#   sudo INSTANCE=production API_DOMAIN=api.pointregister.com CERT_EMAIL=ops@pointregister.com \
#        DEPLOY_USER=deploy DB_HOST=95.111.245.241 ./setup-server.sh
#   sudo INSTANCE=staging API_DOMAIN=api-staging.pointregister.com CERT_EMAIL=ops@pointregister.com \
#        DEPLOY_USER=deploy-staging DB_HOST=95.111.245.241 ./setup-server.sh
#
# Serving the web app from this server as well (self-hosting; production only): add
#   APP_DOMAIN=pointregister.com STORAGE_ORIGINS="https://ik.imagekit.io https://upload.imagekit.io"
#
#   INSTANCE                production (the default) or staging
#   API_DOMAIN              the instance's API name: api.pointregister.com, api-staging.pointregister.com
#   APP_DOMAIN              optional, production only: the web app's name (with its landing page), when this server
#                           serves it. Left
#                           out, no web app site, certificate or release folder is set up, and one set up before is
#                           switched off (its files and certificate stay)
#   WWW_DOMAIN              optional, with APP_DOMAIN only: a name redirected to APP_DOMAIN, on APP_DOMAIN's
#                           certificate
#   CERT_EMAIL              Let's Encrypt's expiry notices go here. Running this script accepts the Let's Encrypt
#                           Subscriber Agreement (https://letsencrypt.org/repository/) for these names.
#   DEPLOY_USER             the existing account CI signs in as for this instance (its SSH key already in
#                           ~/.ssh/authorized_keys). Give each instance its own (deploy, deploy-staging): the
#                           staging key then cannot replace production's JAR
#   STORAGE_ORIGINS         with APP_DOMAIN only (the web app's CSP): the ImageKit, R2 or S3 origins the browser
#                           uploads to and loads images from (space-separated)
#   DB_HOST                 the PostgreSQL server (127.0.0.1 when left out). Another host is reached over TLS
#                           (sslmode=require); its firewall must accept port 5432 from this server only
#   INSTALL_POSTGRES        yes: a local PostgreSQL 16 listening on localhost only (with DB_HOST left out)
#
# It does not write secrets: fill in /etc/<service>/env and (production) backup.env, backup.pgpass and rclone.conf
# afterwards (deploy/README.md, "After the script").
set -Eeuo pipefail
trap 'echo "setup-server.sh failed at line ${LINENO}" >&2' ERR

: "${API_DOMAIN:?set API_DOMAIN}" "${CERT_EMAIL:?set CERT_EMAIL}" "${DEPLOY_USER:?set DEPLOY_USER}"
APP_DOMAIN="${APP_DOMAIN:-}"
WWW_DOMAIN="${WWW_DOMAIN:-}"
STORAGE_ORIGINS="${STORAGE_ORIGINS:-}"
INSTALL_POSTGRES="${INSTALL_POSTGRES:-no}"
INSTANCE="${INSTANCE:-production}"
case "${INSTANCE}" in
    production) SERVICE=asset-api;         PROFILE=prod;    PORT=8081; UPSTREAM=asset_api;         SUFFIX="";         DB_NAME=asset ;;
    staging)    SERVICE=asset-api-staging; PROFILE=staging; PORT=8082; UPSTREAM=asset_api_staging; SUFFIX="-staging"; DB_NAME=asset_staging ;;
    *) echo "INSTANCE is production or staging, not ${INSTANCE}" >&2; exit 1 ;;
esac
DB_HOST="${DB_HOST:-127.0.0.1}"
[[ "${DB_HOST}" =~ ^[A-Za-z0-9.:-]+$ ]] || { echo "not a host: ${DB_HOST}" >&2; exit 1; }
case "${DB_HOST}" in
    127.0.0.1|localhost|::1) DB_SSL="" ; PG_SSLMODE=prefer ;;
    *) DB_SSL="?sslmode=require"; PG_SSLMODE=require
       [[ "${INSTALL_POSTGRES}" != "yes" ]] || { echo "INSTALL_POSTGRES=yes is for a local database: leave DB_HOST out" >&2; exit 1; } ;;
esac
[[ -z "${APP_DOMAIN}" || "${INSTANCE}" == "production" ]] || { echo "APP_DOMAIN: the web app is served with production only" >&2; exit 1; }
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
# A server set up before instances existed has production's sites with their own default_server blocks (now in
# asset-default.conf). The production run rewrites them; a staging run first would leave Nginx unable to reload.
OLD_LAYOUT=no
for f in /etc/nginx/sites-enabled/asset-api.conf /etc/nginx/sites-enabled/asset-http.conf; do
    if [[ -f "${f}" ]] && grep -q default_server "${f}"; then OLD_LAYOUT=yes; fi
done
if [[ "${OLD_LAYOUT}" == "yes" && "${INSTANCE}" != "production" ]]; then
    echo "This server's Nginx sites are from an older set-up: run this script with INSTANCE=production first" >&2
    exit 1
fi

step() { echo; echo "== $*"; }

# The API's site is one file named after its domain: /etc/nginx/sites-available/api.pointregister.com (production) or
# api-staging.pointregister.com (staging), linked under the same name in sites-enabled. A re-run rewrites that file
# only; a hand-made file of the same name is kept in BACKUP first.
API_SITE="/etc/nginx/sites-available/${API_DOMAIN}"
BACKUP="/root/nginx-old-$(date +%F)"
keep_copy() {
    install -d -m 0700 "${BACKUP}"
    cp -p "$1" "${BACKUP}/$2"
    echo "kept a copy of $1 in ${BACKUP}/$2"
}
# Switches off every other enabled site that names $1 (nginx would otherwise warn and serve only one of them)
free_name() {
    local pattern="server_name[^;]*[[:space:]]${1//./\\.}([[:space:];]|$)" f
    for f in /etc/nginx/sites-enabled/*; do
        [[ -e "${f}" || -L "${f}" ]] || continue
        [[ "$(basename "${f}")" == "$1" ]] && continue
        grep -qE "${pattern}" "${f}" 2>/dev/null || continue
        if [[ -L "${f}" ]]; then
            rm -f "${f}"
            echo "switched off ${f}: ${1} is served by ${API_SITE}"
        else
            keep_copy "${f}" "$(basename "${f}").sites-enabled"
            rm -f "${f}"
        fi
    done
}
# Port 80 always; HTTPS once the certificate exists
write_api_site() {
    if [[ -f "${API_SITE}" ]] && ! grep -q "written by setup-server.sh" "${API_SITE}"; then
        keep_copy "${API_SITE}" "${API_DOMAIN}.sites-available"
    fi
    if [[ -f "/etc/nginx/sites-enabled/${API_DOMAIN}" && ! -L "/etc/nginx/sites-enabled/${API_DOMAIN}" ]]; then
        keep_copy "/etc/nginx/sites-enabled/${API_DOMAIN}" "${API_DOMAIN}.sites-enabled"
    fi
    {
        render "${HERE}/nginx/sites/asset-api-http.conf.template"
        if [[ -f "/etc/letsencrypt/live/${API_DOMAIN}/fullchain.pem" ]]; then
            echo
            render "${HERE}/nginx/sites/asset-api.conf.template"
        fi
    } > "${API_SITE}.new"
    mv "${API_SITE}.new" "${API_SITE}"
    ln -sfn "${API_SITE}" "/etc/nginx/sites-enabled/${API_DOMAIN}"
}

# Fills @NAME@ placeholders; the values were checked above, so they hold no sed metacharacters
render() {
    sed -e "s|@APP_DOMAIN@|${APP_DOMAIN}|g" \
        -e "s|@API_DOMAIN@|${API_DOMAIN}|g" \
        -e "s|@WWW_DOMAIN@|${WWW_DOMAIN}|g" \
        -e "s|@API_ORIGIN@|https://${API_DOMAIN}|g" \
        -e "s|@STORAGE_ORIGINS@|${STORAGE_ORIGINS}|g" \
        -e "s|@SERVICE@|${SERVICE}|g" \
        -e "s|@PROFILE@|${PROFILE}|g" \
        -e "s|@PORT@|${PORT}|g" \
        -e "s|@UPSTREAM@|${UPSTREAM}|g" \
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
    echo "Create the roles and database once: sudo -u postgres psql -v db=${DB_NAME} -v owner_pw=... -f scripts/db/create-roles.sql"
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
install -d -m 0750 -o "${DEPLOY_USER}" -g assetapi "/opt/${SERVICE}"
# the backup scripts: root's, so neither the deploy user nor assetbackup can change what the timer runs
install -d -m 0755 -o root -g root /usr/local/lib/asset-backup
# secrets: each file mode 600; the folder can be passed through but not listed
install -d -m 0711 -o root -g root "/etc/${SERVICE}"
install -d -m 0700 -o assetbackup -g assetbackup /var/backups/asset
# the web app's releases, when this server serves it (the deploy user switches the `current` link)
if [[ -n "${APP_DOMAIN}" ]]; then
    install -d -m 0755 -o "${DEPLOY_USER}" -g "${DEPLOY_USER}" /var/www/asset-app /var/www/asset-app/releases
fi
install -d -m 0755 -o root -g root /var/www/letsencrypt

if [[ ! -f "/etc/${SERVICE}/env" ]]; then
    install -m 0600 -o root -g root "${HERE}/env.example" "/etc/${SERVICE}/env"
    # the instance's profile and database (the env file's values win over the unit's)
    sed -i -e "s|^SPRING_PROFILES_ACTIVE=.*|SPRING_PROFILES_ACTIVE=${PROFILE}|" \
           -e "s|^DB_URL=.*|DB_URL=jdbc:postgresql://${DB_HOST}:5432/${DB_NAME}${DB_SSL}|" "/etc/${SERVICE}/env"
    echo "Wrote /etc/${SERVICE}/env from env.example: fill it in before the first start"
fi

step "journald: persistent, 2 GB, 30 days"
install -d -m 0755 /etc/systemd/journald.conf.d
install -m 0644 "${HERE}/journald/asset.conf" /etc/systemd/journald.conf.d/asset.conf
systemctl restart systemd-journald

step "API service"
render "${HERE}/asset-api.service" > "/etc/systemd/system/${SERVICE}.service"
chmod 0644 "/etc/systemd/system/${SERVICE}.service"
sudoers_tmp="$(mktemp)"
render "${HERE}/sudoers/asset-deploy" > "${sudoers_tmp}"
visudo -cf "${sudoers_tmp}"
install -m 0440 -o root -g root "${sudoers_tmp}" "/etc/sudoers.d/asset-deploy${SUFFIX}"
rm -f -- "${sudoers_tmp}"
systemctl daemon-reload
systemctl enable "${SERVICE}"
[[ -f "/opt/${SERVICE}/asset-api.jar" ]] || echo "No JAR yet: the first CI deploy (or scp) puts /opt/${SERVICE}/asset-api.jar in place"

step "Nginx, port 80 first (certificates do not exist yet)"
install -m 0644 "${HERE}/nginx/conf.d/asset-common.conf" /etc/nginx/conf.d/asset-common.conf
for f in asset-tls asset-headers asset-proxy asset-api-locations asset-cloudflare; do
    install -m 0644 "${HERE}/nginx/snippets/${f}.conf" "/etc/nginx/snippets/${f}.conf"
done
rm -f /etc/nginx/sites-enabled/default
# The API's own name is served by one file only: whatever else in sites-enabled names it (asset-api.conf and
# asset-http.conf of an older set-up, a hand-made site) is switched off, a hand-made file kept in ${BACKUP}
free_name "${API_DOMAIN}"
# certificate there already (a re-run): written with its HTTPS block now, so the API stays served while certbot runs
write_api_site
install -m 0644 "${HERE}/nginx/sites/asset-default.conf" /etc/nginx/sites-available/asset-default.conf
ln -sfn /etc/nginx/sites-available/asset-default.conf /etc/nginx/sites-enabled/asset-default.conf
if [[ -n "${APP_DOMAIN}" ]]; then
    render "${HERE}/nginx/sites/asset-http.conf.template" > /etc/nginx/sites-available/asset-http.conf
    ln -sfn /etc/nginx/sites-available/asset-http.conf /etc/nginx/sites-enabled/asset-http.conf
fi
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
# a renewal test of this instance's certificates only: another site's on the server (or an old name whose DNS record
# is gone) does not stop the set-up
for name in ${APP_DOMAIN} "${API_DOMAIN}"; do
    certbot renew --dry-run --cert-name "${name}"
done

step "Nginx, HTTPS sites"
write_api_site
sites=()
if [[ -n "${APP_DOMAIN}" ]]; then
    sites+=(asset-app)
elif [[ "${INSTANCE}" == "production" ]]; then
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
elif [[ "${INSTANCE}" == "production" ]]; then
    rm -f /etc/nginx/sites-enabled/asset-www.conf
fi
nginx -t
systemctl reload nginx

if [[ "${INSTANCE}" == "production" ]]; then
step "Nightly backup (production's database)"
install -m 0755 -o root -g root "${HERE}/backup/asset-db-backup.sh" /usr/local/lib/asset-backup/asset-db-backup.sh
install -m 0755 -o root -g root "${HERE}/backup/asset-db-restore-test.sh" /usr/local/lib/asset-backup/asset-db-restore-test.sh
install -m 0644 "${HERE}/backup/asset-db-backup.service" /etc/systemd/system/asset-db-backup.service
install -m 0644 "${HERE}/backup/asset-db-backup.timer" /etc/systemd/system/asset-db-backup.timer
if [[ ! -f /etc/asset-api/backup.env ]]; then
    install -m 0600 -o root -g root "${HERE}/backup/backup.env.example" /etc/asset-api/backup.env
    sed -i -e "s|^ENVIRONMENT=.*|ENVIRONMENT=prod|" -e "s|^PGHOST=.*|PGHOST=${DB_HOST}|" \
           -e "s|^PGDATABASE=.*|PGDATABASE=${DB_NAME}|" -e "s|^PGSSLMODE=.*|PGSSLMODE=${PG_SSLMODE}|" /etc/asset-api/backup.env
    echo "Wrote /etc/asset-api/backup.env from the example: fill it in"
fi
for f in backup.pgpass rclone.conf; do
    [[ -f "/etc/asset-api/${f}" ]] || install -m 0600 -o assetbackup -g assetbackup /dev/null "/etc/asset-api/${f}"
done
systemctl daemon-reload
systemctl enable --now asset-db-backup.timer
fi

step "Done"
echo "Set up: ${SERVICE} (${INSTANCE}) on 127.0.0.1:${PORT}, https://${API_DOMAIN}, settings in /etc/${SERVICE}/env."
echo "Next: deploy/README.md, \"After the script\" (secrets, first start, first backup and restore test)."
