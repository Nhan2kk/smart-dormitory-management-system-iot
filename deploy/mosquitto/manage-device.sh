#!/bin/sh
# Quản lý tài khoản Mosquitto (file passwd, không commit).
#
#   sudo ./manage-device.sh add <deviceId>      cấp tài khoản thiết bị (username = deviceId đã đăng ký trong iot_devices)
#   sudo ./manage-device.sh remove <deviceId>   thu hồi tài khoản khi gỡ thiết bị
#   sudo ./manage-device.sh backend             tạo/đổi mật khẩu tài khoản sdms-backend (điền vào MQTT_PASSWORD)
#
# Mật khẩu lấy từ biến MQTT_NEW_PASSWORD nếu có, không thì sinh ngẫu nhiên và in ra MỘT lần để nạp vào
# secrets.h của thiết bị hoặc .env.production. Broker đang chạy được nạp lại tài khoản (SIGHUP).
set -eu

DIR=$(cd "$(dirname "$0")" && pwd)
STACK_FILE="$DIR/../compose.stack.yml"
IMAGE=${MOSQUITTO_IMAGE:-eclipse-mosquitto:2.0.20}
PASSWD="$DIR/passwd"
BROKER_UID=1883

usage() {
  echo "Cach dung: $0 add <deviceId> | remove <deviceId> | backend" >&2
  exit 2
}

valid_name() {
  printf '%s' "$1" | grep -Eq '^[A-Za-z0-9_-]{1,50}$'
}

new_password() {
  if [ -n "${MQTT_NEW_PASSWORD:-}" ]; then
    printf '%s' "$MQTT_NEW_PASSWORD"
  else
    head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c1-32
  fi
}

# Chạy mosquitto_passwd trong image broker, giữ quyền file cho user mosquitto (uid 1883) đọc được.
run_passwd() {
  docker run --rm -v "$DIR:/work" "$IMAGE" sh -c \
    "touch /work/passwd && mosquitto_passwd $* && chown $BROKER_UID:$BROKER_UID /work/passwd && chmod 0600 /work/passwd"
}

reload_broker() {
  if docker compose -f "$STACK_FILE" ps --status running --services 2>/dev/null | grep -qx mosquitto; then
    docker compose -f "$STACK_FILE" kill -s HUP mosquitto >/dev/null
    echo "Da nap lai tai khoan cho broker dang chay."
  fi
}

[ $# -ge 1 ] || usage
case "$1" in
  add|backend)
    if [ "$1" = backend ]; then name=sdms-backend; else [ $# -eq 2 ] || usage; name=$2; fi
    valid_name "$name" || { echo "Ten tai khoan khong hop le: $name" >&2; exit 2; }
    password=$(new_password)
    run_passwd -b /work/passwd "'$name'" "'$password'"
    reload_broker
    echo "Tai khoan MQTT: $name"
    echo "Mat khau (chi hien mot lan): $password"
    ;;
  remove)
    [ $# -eq 2 ] || usage
    valid_name "$2" || { echo "Ten tai khoan khong hop le: $2" >&2; exit 2; }
    [ -f "$PASSWD" ] || { echo "Chua co file passwd." >&2; exit 1; }
    run_passwd -D /work/passwd "'$2'"
    reload_broker
    echo "Da thu hoi tai khoan MQTT: $2"
    ;;
  *)
    usage
    ;;
esac
