#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────────────────────
#  4K installer — turns a fresh Linux server (Oracle Cloud Always Free, or any
#  Ubuntu/Debian/Oracle Linux VPS) into your personal debrid with HTTPS.
#
#  Normally you never run this by hand: the 3-line cloud-init snippet in
#  README.md downloads and runs it automatically when the server first boots.
#
#  Manual use (as root):   FOURK_PASSWORD='your-password' bash install.sh
#  Update later:           sudo 4k-update
# ──────────────────────────────────────────────────────────────────────────────
set -uo pipefail
export HOME="${HOME:-/root}"   # cloud-init may run us without HOME (npm needs it)
export PATH="/usr/local/bin:/usr/local/sbin:/usr/sbin:/usr/bin:/sbin:/bin:${PATH:-}"
exec > >(tee -a /var/log/4k-install.log) 2>&1
echo "==== 4K install started $(date -u) ===="

REPO="${FOURK_REPO:-anpark101/4k}"
BRANCH="${FOURK_BRANCH:-main}"
APP_DIR=/opt/4k
DATA_DIR=/var/lib/4k
ENV_FILE=/etc/4k.env
TORRENT_PORT=6881

if [ "$(id -u)" != "0" ]; then echo "Please run as root (sudo)"; exit 1; fi

case "$(uname -m)" in
  x86_64|amd64) ARCH=x64; CADDY_ARCH=amd64; FF_ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64; CADDY_ARCH=arm64; FF_ARCH=arm64 ;;
  *) echo "Unsupported CPU $(uname -m)"; exit 1 ;;
esac

retry() { local n=0; until "$@"; do n=$((n+1)); [ $n -ge 5 ] && return 1; echo "retry $n: $*"; sleep $((n*5)); done; }

# ── 1. swap (helps the 1 GB "micro" servers) ────────────────────────────────
if [ ! -f /swapfile ] && [ "$(awk '/MemTotal/{print $2}' /proc/meminfo)" -lt 3000000 ]; then
  echo "Adding 2 GB swap"
  (fallocate -l 2G /swapfile || dd if=/dev/zero of=/swapfile bs=1M count=2048) && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile && echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

# ── 2. system packages ─────────────────────────────────────────────────────
HAVE_FFMPEG=0
if command -v apt-get >/dev/null; then
  export DEBIAN_FRONTEND=noninteractive
  # cloud-init / unattended-upgrades may hold the apt lock at first boot
  for i in $(seq 1 60); do fuser /var/lib/dpkg/lock-frontend >/dev/null 2>&1 || break; sleep 5; done
  retry apt-get update -y
  retry apt-get install -y curl ca-certificates tar xz-utils build-essential python3 iptables
  apt-get install -y ffmpeg && HAVE_FFMPEG=1
elif command -v dnf >/dev/null || command -v yum >/dev/null; then
  PM=$(command -v dnf || command -v yum)
  retry $PM install -y curl ca-certificates tar xz gzip make gcc-c++ python3
fi
if [ "$HAVE_FFMPEG" = "0" ] && ! command -v ffmpeg >/dev/null; then
  echo "Installing static ffmpeg"
  TMP=$(mktemp -d)
  if retry curl -fsSL "https://johnvansickle.com/ffmpeg/releases/ffmpeg-release-${FF_ARCH}-static.tar.xz" -o "$TMP/ff.tar.xz"; then
    tar -xJf "$TMP/ff.tar.xz" -C "$TMP" && cp "$TMP"/ffmpeg-*-static/ffmpeg "$TMP"/ffmpeg-*-static/ffprobe /usr/local/bin/ || true
  fi
  rm -rf "$TMP"
fi

# ── 3. Node.js 22 ───────────────────────────────────────────────────────────
if ! command -v node >/dev/null || [ "$(node -p 'process.versions.node.split(".")[0]')" -lt 22 ]; then
  echo "Installing Node.js 22"
  NODE_FILE=$(curl -fsSL https://nodejs.org/dist/latest-v22.x/SHASUMS256.txt | awk "/linux-${ARCH}.tar.gz/{print \$2}" | head -1)
  retry curl -fsSL "https://nodejs.org/dist/latest-v22.x/${NODE_FILE}" -o /tmp/node.tar.gz
  rm -rf /opt/node && mkdir -p /opt/node && tar -xzf /tmp/node.tar.gz -C /opt/node --strip-components=1
  ln -sf /opt/node/bin/node /usr/local/bin/node
  ln -sf /opt/node/bin/npm /usr/local/bin/npm
  ln -sf /opt/node/bin/npx /usr/local/bin/npx
  rm -f /tmp/node.tar.gz
fi
node -v

# ── 4. the 4K app ───────────────────────────────────────────────────────────
id fourk >/dev/null 2>&1 || useradd --system --home "$DATA_DIR" --shell /usr/sbin/nologin fourk
mkdir -p "$APP_DIR" "$DATA_DIR"
TMP=$(mktemp -d)
retry curl -fsSL "https://codeload.github.com/${REPO}/tar.gz/refs/heads/${BRANCH}" -o "$TMP/app.tgz" || { echo "Could not download app"; exit 1; }
tar -xzf "$TMP/app.tgz" -C "$TMP"
SRC=$(find "$TMP" -mindepth 1 -maxdepth 1 -type d | head -1)
rm -rf "$APP_DIR.new" && cp -r "$SRC" "$APP_DIR.new"
( cd "$APP_DIR.new" && (npm ci --omit=dev --no-audit --no-fund || npm install --omit=dev --no-audit --no-fund) ) || { echo "npm install failed"; exit 1; }
rm -rf "$APP_DIR.old"; [ -d "$APP_DIR" ] && mv "$APP_DIR" "$APP_DIR.old"; mv "$APP_DIR.new" "$APP_DIR"; rm -rf "$APP_DIR.old" "$TMP"
chown -R fourk:fourk "$DATA_DIR"
cp "$APP_DIR/deploy/install.sh" /usr/local/bin/4k-install.sh 2>/dev/null || true

# ── 5. config ───────────────────────────────────────────────────────────────
OLD_PASS=""
[ -f "$ENV_FILE" ] && OLD_PASS=$(grep '^PASSWORD=' "$ENV_FILE" | cut -d= -f2-)
PASS="${FOURK_PASSWORD:-$OLD_PASS}"
if [ -z "$PASS" ] || [ "$PASS" = "CHANGE-ME" ]; then
  PASS=$(tr -dc 'a-zA-Z0-9' </dev/urandom | head -c 10)
  echo "!!! No password given — generated one: $PASS (see $ENV_FILE)"
fi
cat > "$ENV_FILE" <<EOF
PASSWORD=$PASS
HOST=127.0.0.1
PORT=8080
DATA_DIR=$DATA_DIR
TORRENT_PORT=$TORRENT_PORT
KEEP_HOURS=${FOURK_KEEP_HOURS:-48}
MIN_FREE_GB=${FOURK_MIN_FREE_GB:-3}
UPLOAD_LIMIT_KB=${FOURK_UPLOAD_LIMIT_KB:-0}
EOF
chmod 600 "$ENV_FILE"

cat > /etc/systemd/system/4k.service <<EOF
[Unit]
Description=4K personal debrid
After=network-online.target
Wants=network-online.target

[Service]
User=fourk
EnvironmentFile=$ENV_FILE
WorkingDirectory=$APP_DIR
ExecStart=/usr/local/bin/node $APP_DIR/server.js
Restart=always
RestartSec=3
LimitNOFILE=65535
Environment=PATH=/usr/local/bin:/usr/bin:/bin

[Install]
WantedBy=multi-user.target
EOF

# ── 6. HTTPS with Caddy + free sslip.io hostname ───────────────────────────
if ! command -v caddy >/dev/null; then
  retry curl -fsSL "https://caddyserver.com/api/download?os=linux&arch=${CADDY_ARCH}" -o /usr/local/bin/caddy && chmod +x /usr/local/bin/caddy
fi
PUBLIC_IP=$(curl -fsS4 --max-time 10 https://api.ipify.org || curl -fsS4 --max-time 10 https://ifconfig.me || curl -fsS4 --max-time 10 https://icanhazip.com)
PUBLIC_IP=$(echo "$PUBLIC_IP" | tr -d '[:space:]')
HOSTNAME_4K="${FOURK_DOMAIN:-$(echo "$PUBLIC_IP" | tr . -).sslip.io}"
mkdir -p /etc/caddy /var/lib/caddy
cat > /etc/caddy/Caddyfile <<EOF
{
	storage file_system /var/lib/caddy
}

$HOSTNAME_4K {
	encode gzip
	reverse_proxy 127.0.0.1:8080 {
		flush_interval -1
	}
}
EOF
cat > /etc/systemd/system/caddy-4k.service <<EOF
[Unit]
Description=Caddy HTTPS for 4K
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=/usr/local/bin/caddy run --config /etc/caddy/Caddyfile --adapter caddyfile
ExecReload=/usr/local/bin/caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile
Restart=always
RestartSec=5
LimitNOFILE=65535
Environment=HOME=/var/lib/caddy

[Install]
WantedBy=multi-user.target
EOF

# ── 7. firewall (inside the server) ─────────────────────────────────────────
if command -v firewall-cmd >/dev/null && systemctl is-active --quiet firewalld; then
  for p in 80/tcp 443/tcp 443/udp $TORRENT_PORT/tcp $TORRENT_PORT/udp $((TORRENT_PORT+1))/udp; do firewall-cmd --permanent --add-port=$p; done
  firewall-cmd --reload
elif command -v iptables >/dev/null; then
  add_rule() { iptables -C INPUT "$@" 2>/dev/null || iptables -I INPUT 1 "$@"; }
  add_rule -p tcp -m multiport --dports 80,443,$TORRENT_PORT -j ACCEPT
  add_rule -p udp -m multiport --dports 443,$TORRENT_PORT,$((TORRENT_PORT+1)) -j ACCEPT
  if command -v netfilter-persistent >/dev/null; then netfilter-persistent save; elif [ -d /etc/iptables ]; then iptables-save > /etc/iptables/rules.v4; fi
fi

# ── 8. update helper ────────────────────────────────────────────────────────
cat > /usr/local/bin/4k-update <<EOF
#!/bin/bash
curl -fsSL https://raw.githubusercontent.com/${REPO}/${BRANCH}/deploy/install.sh | FOURK_REPO=${REPO} FOURK_BRANCH=${BRANCH} bash
EOF
chmod +x /usr/local/bin/4k-update

# weekly auto-update (Sunday 04:00 UTC) so you never have to touch the server
echo "0 4 * * 0 root /usr/local/bin/4k-update >/dev/null 2>&1" > /etc/cron.d/4k-update

systemctl daemon-reload
systemctl enable 4k caddy-4k >/dev/null 2>&1
systemctl restart 4k
systemctl restart caddy-4k

echo
echo "================================================================"
echo "  4K is ready:  https://$HOSTNAME_4K"
echo "  Password:     (the one you set — stored in $ENV_FILE)"
echo "================================================================"
echo "https://$HOSTNAME_4K" > /etc/4k-url
