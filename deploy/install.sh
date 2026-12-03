#!/bin/bash
# MoriMail one-click deploy: docker-mailserver + mailadmin panel + Caddy.
#
#   sudo bash deploy/install.sh
#
# Safe to re-run: existing secrets, DKIM keys and mailboxes are kept.
# Non-interactive / testing overrides:
#   MORIMAIL_DOMAIN=example.com MORIMAIL_EMAIL=hello@example.com
#   MORIMAIL_VPS_IP=203.0.113.10 SKIP_DNS_CHECK=1 DRY_RUN=1
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(dirname "$SCRIPT_DIR")"
MAILADMIN_SRC="$REPO_DIR/server/mailadmin.py"
WEBMAIL_SRC="$REPO_DIR/server/webmail.py"
DRY_RUN="${DRY_RUN:-0}"

if [ "$DRY_RUN" = "1" ]; then
  BASE_DIR="$(mktemp -d)/morimail"
  echo "[dry-run] files will be generated under $BASE_DIR"
else
  BASE_DIR="/opt/morimail"
fi
ADMIN_DIR="$BASE_DIR/admin"
WEBMAIL_DIR="$BASE_DIR/webmail"
MS_DIR="$BASE_DIR/mailserver"
CONFIG_FILE="$BASE_DIR/.env"

say() { printf '\n== %s ==\n' "$*"; }
run() {
  if [ "$DRY_RUN" = "1" ]; then echo "[dry-run] $*"; else "$@"; fi
}
prompt() { # prompt VAR "question" "default"
  local var="$1" q="$2" def="${3:-}" val=""
  if [ -n "${!var:-}" ]; then return; fi
  if [ -t 0 ]; then
    if [ -n "$def" ]; then read -r -p "$q [$def]: " val || true; else read -r -p "$q: " val || true; fi
  fi
  printf -v "$var" '%s' "${val:-$def}"
}

# ---------- preflight ----------
say "Preflight checks"
if [ "$DRY_RUN" != "1" ] && [ "$(id -u)" != "0" ]; then
  echo "Please run as root: sudo bash deploy/install.sh"; exit 1
fi
if [ -r /etc/os-release ]; then . /etc/os-release; fi
case "${ID:-}" in
  ubuntu|debian) echo "OS: ${PRETTY_NAME:-$ID}" ;;
  *) echo "Warning: tested on Ubuntu/Debian, this looks like ${ID:-unknown}. Continuing anyway." ;;
esac
if [ ! -f "$MAILADMIN_SRC" ] || [ ! -f "$WEBMAIL_SRC" ]; then
  echo "Cannot find server files under $REPO_DIR/server — run this script from a full MoriMail checkout."; exit 1
fi

SSH_PORT="$(ss -tlnp 2>/dev/null | grep -oE 'sshd.*:([0-9]+)' | grep -oE '[0-9]+$' | head -1 || true)"
SSH_PORT="${SSH_PORT:-22}"
echo "SSH port detected: $SSH_PORT (it will be allowed in the firewall first)"

for p in 25 80 443 587 993; do
  if ss -tln 2>/dev/null | grep -qE "[:.]$p[[:space:]]"; then
    echo "Port $p is already in use. Stop the service using it (postfix/exim4/nginx/apache2?) and re-run."
    echo "This script never stops other services for you."
    [ "$DRY_RUN" = "1" ] || exit 1
  fi
done

RAM_MB="$(free -m 2>/dev/null | awk '/^Mem:/{print $2}')"
SWAP_MB="$(free -m 2>/dev/null | awk '/^Swap:/{print $2}')"
echo "RAM: ${RAM_MB:-?} MB, swap: ${SWAP_MB:-?} MB"
if [ "$DRY_RUN" != "1" ] && [ "${RAM_MB:-9999}" -le 1536 ] && [ "${SWAP_MB:-0}" -eq 0 ]; then
  echo "Small RAM and no swap. Creating a 2 GB swapfile so the mail server stays stable..."
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

# outbound port 25 probe (MOCK_PORT25=open|blocked overrides, for testing)
PORT25="${MOCK_PORT25:-}"
if [ -z "$PORT25" ]; then
  if timeout 5 bash -c '</dev/tcp/gmail-smtp-in.l.google.com/25' 2>/dev/null; then PORT25=open; else PORT25=blocked; fi
fi
echo "Outbound port 25: $PORT25"

# ---------- configuration ----------
say "Configuration"
mkdir -p "$BASE_DIR" "$ADMIN_DIR" "$WEBMAIL_DIR" "$MS_DIR"
if [ -f "$CONFIG_FILE" ]; then
  while IFS='=' read -r k v; do
    case "$k" in
      MORIMAIL_DOMAIN|MORIMAIL_EMAIL|MORIMAIL_VPS_IP|MORIMAIL_MAILBOX_PASSWORD|RELAY_HOST|RELAY_PORT|RELAY_USER|RELAY_PASSWORD)
        printf -v "$k" '%s' "$v" ;;
    esac
  done < "$CONFIG_FILE"
  echo "Loaded existing config from $CONFIG_FILE (re-run keeps your settings)"
fi
prompt MORIMAIL_DOMAIN "Your mail domain (e.g. example.com)" ""
if [ -z "${MORIMAIL_DOMAIN:-}" ]; then echo "A domain is required."; exit 1; fi
MAIL_HOST="mail.$MORIMAIL_DOMAIN"
ADMIN_HOST="admin.$MORIMAIL_DOMAIN"
WEBMAIL_HOST="webmail.$MORIMAIL_DOMAIN"
prompt MORIMAIL_EMAIL "First mailbox" "hello@$MORIMAIL_DOMAIN"
prompt MORIMAIL_VPS_IP "This server's public IPv4" "$(curl -4 -s --max-time 5 https://api.ipify.org || true)"
# Strict input validation: these values are interpolated into generated
# configuration, so accept only a plain domain, mailbox and IPv4.
if ! printf '%s' "$MORIMAIL_DOMAIN" | grep -Eq '^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$'; then
  echo "Invalid domain: $MORIMAIL_DOMAIN"; exit 1
fi
if ! printf '%s' "$MORIMAIL_EMAIL" | grep -Eq '^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$'; then
  echo "Invalid mailbox address: $MORIMAIL_EMAIL"; exit 1
fi
case "$MORIMAIL_EMAIL" in
  *@$MORIMAIL_DOMAIN) ;;
  *) echo "Mailbox must be at @$MORIMAIL_DOMAIN"; exit 1 ;;
esac
if ! printf '%s' "$MORIMAIL_VPS_IP" | grep -Eq '^([0-9]{1,3}\.){3}[0-9]{1,3}$'; then
  echo "Invalid IPv4 address: $MORIMAIL_VPS_IP"; exit 1
fi
if [ -z "${MORIMAIL_MAILBOX_PASSWORD:-}" ]; then
  MORIMAIL_MAILBOX_PASSWORD="$(openssl rand -base64 18 | tr -d '/+=' | head -c 20)"
  GENERATED_MAILBOX_PW=1
fi

RELAY_HOST="${RELAY_HOST:-}"; RELAY_PORT="${RELAY_PORT:-587}"; RELAY_USER="${RELAY_USER:-}"; RELAY_PASSWORD="${RELAY_PASSWORD:-}"
# A relay saved from a previous run is always kept, whatever the
# port-25 probe says today; only offer setup when none is configured.
if [ -n "$RELAY_HOST" ]; then
  echo "Keeping your existing relay ($RELAY_HOST)."
elif [ "$PORT25" = "blocked" ]; then
  echo "Your provider seems to block outbound port 25. Receiving mail still works;"
  echo "sending needs either a provider unblock or an SMTP relay (e.g. Brevo, free tier)."
  prompt SETUP_RELAY "Configure an SMTP relay now? (y/n)" "n"
  if [ "${SETUP_RELAY:-n}" = "y" ]; then
    prompt RELAY_HOST "Relay host" "smtp-relay.brevo.com"
    prompt RELAY_PORT "Relay port" "587"
    prompt RELAY_USER "Relay username" ""
    prompt RELAY_PASSWORD "Relay password / SMTP key" ""
  fi
fi

if [ -n "$RELAY_HOST" ]; then
  if ! printf '%s' "$RELAY_HOST" | grep -Eq '^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$'; then
    echo "Invalid relay host: $RELAY_HOST"; exit 1
  fi
  case "$RELAY_PORT" in *[!0-9]*|'') echo "Invalid relay port: $RELAY_PORT"; exit 1 ;; esac
fi

# admin panel password: generate once, never overwrite
if [ ! -f "$ADMIN_DIR/.admin_pw" ]; then
  ( umask 077; openssl rand -base64 24 > "$ADMIN_DIR/.admin_pw" )
  chmod 600 "$ADMIN_DIR/.admin_pw"
fi

# ---------- packages ----------
say "Installing packages (Docker, Caddy, Certbot)"
run apt-get update -qq
run apt-get install -y -qq curl ca-certificates dnsutils ufw python3 certbot openssl >/dev/null
if ! command -v docker >/dev/null; then
  run bash -c 'curl -fsSL https://get.docker.com | sh'
fi
if ! command -v caddy >/dev/null; then
  run bash -c 'apt-get install -y -qq debian-keyring debian-archive-keyring apt-transport-https >/dev/null'
  run bash -c 'curl -1sLf https://dl.cloudsmith.io/public/caddy/stable/gpg.key | gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg'
  run bash -c 'curl -1sLf https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt | tee /etc/apt/sources.list.d/caddy-stable.list >/dev/null'
  run apt-get update -qq
  run apt-get install -y -qq caddy >/dev/null
fi

# ---------- firewall ----------
say "Firewall"
run ufw allow "$SSH_PORT/tcp"
run ufw allow 25/tcp
run ufw allow 80/tcp
run ufw allow 443/tcp
run ufw allow 587/tcp
run ufw allow 993/tcp
run ufw --force enable

# ---------- mail server files ----------
say "Writing mail server configuration"
mkdir -p "$MS_DIR/dms/mail-data" "$MS_DIR/dms/mail-state" "$MS_DIR/dms/mail-logs" "$MS_DIR/dms/config"
cat > "$MS_DIR/docker-compose.yml" <<EOF
services:
  mailserver:
    image: ghcr.io/docker-mailserver/docker-mailserver:14.0.0
    container_name: mailserver
    hostname: $MAIL_HOST
    env_file: mailserver.env
    ports:
      - "25:25"
      - "587:587"
      - "993:993"
    volumes:
      - ./dms/mail-data:/var/mail
      - ./dms/mail-state:/var/mail-state
      - ./dms/mail-logs:/var/log/mail
      - ./dms/config:/tmp/docker-mailserver
      - /etc/letsencrypt:/etc/letsencrypt:ro
      - /etc/localtime:/etc/localtime:ro
    cap_add:
      - NET_ADMIN
    restart: unless-stopped
EOF
{
  echo "OVERRIDE_HOSTNAME=$MAIL_HOST"
  echo "ONE_DIR=1"
  echo "PERMIT_DOCKER=none"
  echo "SSL_TYPE=letsencrypt"
  echo "ENABLE_FAIL2BAN=1"
  echo "ENABLE_CLAMAV=0"
  echo "ENABLE_SPAMASSASSIN=0"
  echo "ENABLE_AMAVIS=0"
  echo "ENABLE_OPENDKIM=1"
  echo "ENABLE_OPENDMARC=1"
  echo "ENABLE_POLICYD_SPF=1"
  echo "SPOOF_PROTECTION=1"
  echo "POSTFIX_MESSAGE_SIZE_LIMIT=26214400"
  if [ -n "$RELAY_HOST" ]; then
    echo "RELAY_HOST=$RELAY_HOST"
    echo "RELAY_PORT=$RELAY_PORT"
    echo "RELAY_USER=$RELAY_USER"
    echo "RELAY_PASSWORD=$RELAY_PASSWORD"
  fi
} > "$MS_DIR/mailserver.env"
chmod 600 "$MS_DIR/mailserver.env"
cp "$MAILADMIN_SRC" "$ADMIN_DIR/mailadmin.py"
cp "$WEBMAIL_SRC" "$WEBMAIL_DIR/webmail.py"

# DKIM (skip if keys exist: regenerating would break live DNS)
DKIM_TXT_FILE="$MS_DIR/dms/config/opendkim/keys/$MORIMAIL_DOMAIN/mail.txt"
if [ ! -f "$DKIM_TXT_FILE" ]; then
  run docker compose -f "$MS_DIR/docker-compose.yml" run --rm --no-deps mailserver setup config dkim keysize 2048
fi

# ---------- DNS ----------
say "DNS records"
SPF_VALUE="v=spf1 mx -all"
if [ -n "$RELAY_HOST" ] && [ "${RELAY_HOST#*brevo}" != "$RELAY_HOST" ]; then
  SPF_VALUE="v=spf1 mx include:spf.brevo.com ~all"
fi
DKIM_VALUE="(generated on the server; re-run to print)"
if [ -f "$DKIM_TXT_FILE" ]; then
  DKIM_VALUE="$(tr -d '\n' < "$DKIM_TXT_FILE" | sed -E 's/.*\( *//; s/ *\).*//; s/"//g; s/  +/ /g')"
fi
cat <<EOF
Add these records at your DNS provider (TTL 300 if asked):

  Type  Host            Value
  A     mail            $MORIMAIL_VPS_IP
  A     admin           $MORIMAIL_VPS_IP
  A     webmail         $MORIMAIL_VPS_IP
  MX    @               $MAIL_HOST   (priority 10)
  TXT   @               "$SPF_VALUE"
  TXT   mail._domainkey "$DKIM_VALUE"
  TXT   _dmarc          "v=DMARC1; p=quarantine; rua=mailto:postmaster@$MORIMAIL_DOMAIN"

Also set PTR / reverse DNS for $MORIMAIL_VPS_IP to $MAIL_HOST in your VPS
provider panel (not at the domain registrar). Without PTR, direct sending
may be flagged; a relay (see DEPLOY.md) also solves it.
EOF

dns_check() {
  local ok=1
  check_rec() { # name expected-substring label
    if dig +short "$2" "$1" @1.1.1.1 2>/dev/null | grep -qi "$3"; then echo "  [OK] $4"; else echo "  [missing] $4"; ok=0; fi
  }
  check_rec "$MAIL_HOST" A "$MORIMAIL_VPS_IP" "A mail"
  check_rec "$ADMIN_HOST" A "$MORIMAIL_VPS_IP" "A admin"
  check_rec "$WEBMAIL_HOST" A "$MORIMAIL_VPS_IP" "A webmail"
  check_rec "$MORIMAIL_DOMAIN" MX "$MAIL_HOST" "MX"
  check_rec "$MORIMAIL_DOMAIN" TXT "v=spf1" "SPF"
  check_rec "mail._domainkey.$MORIMAIL_DOMAIN" TXT "v=DKIM1" "DKIM"
  check_rec "_dmarc.$MORIMAIL_DOMAIN" TXT "v=DMARC1" "DMARC"
  [ "$ok" = "1" ]
}
if [ "${SKIP_DNS_CHECK:-0}" != "1" ] && [ "$DRY_RUN" != "1" ]; then
  while true; do
    if dns_check; then echo "All DNS records look good."; break; fi
    if [ -t 0 ]; then
      read -r -p "Press Enter to re-check, w to wait & poll, s to skip non-A checks: " ans || ans=s
      case "${ans:-}" in
        s|S) break ;;
        w|W) for i in $(seq 1 20); do sleep 15; if dns_check; then break 2; fi; done ;;
        *) ;;
      esac
    else
      echo "DNS not ready yet; re-run the script after records propagate."; exit 1
    fi
  done
fi

# ---------- TLS + reverse proxy ----------
say "TLS certificates and admin panel HTTPS"
if [ "$DRY_RUN" = "1" ]; then CADDYFILE="$BASE_DIR/Caddyfile"; else CADDYFILE="/etc/caddy/Caddyfile"; fi
mkdir -p "$(dirname "$CADDYFILE")"
cat > "$CADDYFILE" <<EOF
$ADMIN_HOST {
	reverse_proxy 127.0.0.1:8787
}

$WEBMAIL_HOST {
	reverse_proxy 127.0.0.1:8788
}

http://$MAIL_HOST {
	root * /var/www/certbot
	file_server
}
EOF
run mkdir -p /var/www/certbot
run systemctl reload caddy
if [ "$DRY_RUN" = "1" ] || [ ! -f "/etc/letsencrypt/live/$MAIL_HOST/fullchain.pem" ]; then
  run certbot certonly --webroot -w /var/www/certbot -d "$MAIL_HOST" \
    --non-interactive --agree-tos -m "postmaster@$MORIMAIL_DOMAIN"
fi

# ---------- admin panel service ----------
say "Admin panel service"
if [ "$DRY_RUN" = "1" ]; then UNIT_FILE="$BASE_DIR/morimail-admin.service"; else UNIT_FILE="/etc/systemd/system/morimail-admin.service"; fi
cat > "$UNIT_FILE" <<EOF
[Unit]
Description=MoriMail admin panel
After=network.target docker.service

[Service]
ExecStart=/usr/bin/python3 $ADMIN_DIR/mailadmin.py
WorkingDirectory=$ADMIN_DIR
Environment=MAILADMIN_DOMAINS=$MORIMAIL_DOMAIN
Environment=MAILADMIN_PROTECTED=$MORIMAIL_EMAIL
Environment=MAILADMIN_BIND=127.0.0.1
Environment=MAILADMIN_COOKIE_SECURE=1
Restart=on-failure

[Install]
WantedBy=multi-user.target
EOF
run systemctl daemon-reload
run systemctl enable --now morimail-admin

# ---------- webmail service ----------
say "Webmail service"
if [ "$DRY_RUN" = "1" ]; then WUNIT_FILE="$BASE_DIR/morimail-webmail.service"; else WUNIT_FILE="/etc/systemd/system/morimail-webmail.service"; fi
cat > "$WUNIT_FILE" <<EOF
[Unit]
Description=MoriMail webmail
After=network.target docker.service

[Service]
ExecStart=/usr/bin/python3 $WEBMAIL_DIR/webmail.py
WorkingDirectory=$WEBMAIL_DIR
Environment=WEBMAIL_BIND=127.0.0.1
Environment=WEBMAIL_PORT=8788
Environment=WEBMAIL_IMAP_HOST=$MAIL_HOST
Environment=WEBMAIL_SMTP_HOST=$MAIL_HOST
Environment=WEBMAIL_TLS_VERIFY=1
Environment=WEBMAIL_COOKIE_SECURE=1
Restart=on-failure

[Install]
WantedBy=multi-user.target
EOF
run systemctl daemon-reload
run systemctl enable --now morimail-webmail

# ---------- start mail server ----------
say "Starting the mail server"
ACCOUNT_CREATED=0
[ "$DRY_RUN" = "1" ] && ACCOUNT_CREATED=1
run docker compose -f "$MS_DIR/docker-compose.yml" up -d
if [ "$DRY_RUN" != "1" ]; then
  for i in $(seq 1 30); do
    if docker exec mailserver setup email list >/dev/null 2>&1; then break; fi
    sleep 2
  done
  if ! docker exec mailserver setup email list 2>/dev/null | grep -oE '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' | grep -Fxq "$MORIMAIL_EMAIL"; then
    docker exec mailserver setup email add "$MORIMAIL_EMAIL" "$MORIMAIL_MAILBOX_PASSWORD"
    ACCOUNT_CREATED=1
  fi
  docker exec mailserver setup alias add "postmaster@$MORIMAIL_DOMAIN" "$MORIMAIL_EMAIL" 2>/dev/null || true
fi

# ---------- save config + summary ----------
{
  echo "MORIMAIL_DOMAIN=$MORIMAIL_DOMAIN"
  echo "MORIMAIL_EMAIL=$MORIMAIL_EMAIL"
  echo "MORIMAIL_VPS_IP=$MORIMAIL_VPS_IP"
  echo "MORIMAIL_MAILBOX_PASSWORD=$MORIMAIL_MAILBOX_PASSWORD"
  echo "RELAY_HOST=$RELAY_HOST"
  echo "RELAY_PORT=$RELAY_PORT"
  echo "RELAY_USER=$RELAY_USER"
  echo "RELAY_PASSWORD=$RELAY_PASSWORD"
} > "$CONFIG_FILE"
chmod 600 "$CONFIG_FILE"

say "Done"
cat <<EOF
Your mail server is ready.

Webmail:      https://$WEBMAIL_HOST  (log in with your mailbox)
Admin panel:  https://$ADMIN_HOST
Admin password: $(cat "$ADMIN_DIR/.admin_pw")   (saved in $ADMIN_DIR/.admin_pw)

First mailbox: $MORIMAIL_EMAIL
$(if [ "$ACCOUNT_CREATED" = "1" ]; then echo "Mailbox password: $MORIMAIL_MAILBOX_PASSWORD"; else echo "Mailbox password: unchanged (existing mailbox kept; saved in $CONFIG_FILE)"; fi)

In the MoriMail app, open Server settings and enter:
  Host:        $MAIL_HOST
  IMAP port:   993
  SMTP port:   587
  Admin URL:   https://$ADMIN_HOST

Then log in with $MORIMAIL_EMAIL and the mailbox password above.
Re-running this script is safe: it keeps your mail, keys and passwords.
EOF
