#!/bin/sh
# Chép chứng chỉ Let's Encrypt của domain cho listener TLS :8883 của Mosquitto rồi khởi động lại broker.
# Chạy tay lần đầu, sau đó gắn làm deploy hook để tự chạy mỗi khi certbot gia hạn:
#   sudo ln -s "$(pwd)/install-certs.sh" /etc/letsencrypt/renewal-hooks/deploy/sdms-mosquitto.sh
set -eu

DIR=$(cd "$(dirname "$0")" && pwd)
STACK_FILE="$DIR/../compose.stack.yml"
DOMAIN=${MQTT_TLS_DOMAIN:-sdms-server.duckdns.org}
LIVE="/etc/letsencrypt/live/$DOMAIN"
DEST="$DIR/certs"
BROKER_UID=1883

[ -f "$LIVE/fullchain.pem" ] && [ -f "$LIVE/privkey.pem" ] || {
  echo "Khong tim thay chung chi cua $DOMAIN trong $LIVE" >&2
  exit 1
}

install -d -m 0750 "$DEST"
cp -L "$LIVE/fullchain.pem" "$LIVE/privkey.pem" "$DEST/"
chown -R "$BROKER_UID:$BROKER_UID" "$DEST"
chmod 0600 "$DEST/fullchain.pem" "$DEST/privkey.pem"

[ -f "$DIR/conf.d/tls.conf" ] || cp "$DIR/conf.d/tls.conf.example" "$DIR/conf.d/tls.conf"

if docker compose -f "$STACK_FILE" ps --status running --services 2>/dev/null | grep -qx mosquitto; then
  docker compose -f "$STACK_FILE" restart mosquitto
fi
echo "Da cai chung chi TLS cho Mosquitto ($DOMAIN)."
