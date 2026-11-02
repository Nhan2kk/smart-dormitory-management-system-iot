# Smart Dormitory IoT Service

Swagger local: `http://localhost:8081/api/sdms/v1/swagger-ui/index.html`.
Xem [hướng dẫn Swagger AI/IoT qua domain deploy](docs/SWAGGER_DEPLOY.md).

IoT microservice sử dụng Spring Boot 4.1 và Java 21. Phiên bản đầu cung cấp controller
kiểm tra để xác minh build, container và kết nối nội bộ trước khi tích hợp MQTT/ESP32.

## API kiểm tra

```http
POST /api/sdms/v1/iot/test
Content-Type: application/json
```

```json
{
  "deviceId": "esp32-test-01",
  "message": "Kiểm tra kết nối"
}
```

Health check:

```http
POST /api/sdms/v1/health/live
```

Mọi lỗi và cảnh báo do ứng dụng sinh ra đều trả về bằng tiếng Việt. Trường `code` giữ
định danh kỹ thuật ổn định để các service khác xử lý.

## Chạy test

```bash
mvn verify
```

## Chạy riêng bằng Docker

```bash
cp .env.example .env
docker compose up -d --build
curl -X POST http://127.0.0.1:8081/api/sdms/v1/health/live
```

## Deploy ba service cùng lúc

Clone ba repository cạnh nhau:

```text
/opt/sdms/
├── smart-dormitory-management-system-server/
├── smart-dormitory-management-system-ai/
└── smart-dormitory-management-system-iot/
```

Chuẩn bị `.env.production` của backend, `.env` của AI và `.env` của IoT, sau đó chạy:

```bash
cd /opt/sdms
docker compose \
  -f smart-dormitory-management-system-iot/deploy/compose.stack.yml \
  config --quiet

docker compose \
  -f smart-dormitory-management-system-iot/deploy/compose.stack.yml \
  up -d --build
```

Ba container dùng chung mạng `sdms-internal`. Backend gọi nội bộ:

```text
http://ai-service:8000
http://iot-service:8081
```

Các cổng 8000, 8080 và 8081 chỉ bind vào `127.0.0.1` của VM; Nginx là cổng public.

## MQTT broker (Mosquitto)

ESP32 gửi số đo qua `mqtts://sdms-server.duckdns.org:8883`, Backend subscribe trong mạng `sdms-internal`
(`tcp://mosquitto:1883`) và trả ACK cho thiết bị. Chưa cấu hình MQTT thì mọi thứ vẫn chạy qua HTTPS như trước.
Thiết kế chi tiết: `docs/plans/MQTT_BROKER_IMPLEMENTATION_PLAN.md` (repo tổng).

Cài lần đầu trên VM (thư mục `deploy/mosquitto/`):

```bash
cd /opt/sdms/smart-dormitory-management-system-iot/deploy/mosquitto
sudo sh ./manage-device.sh backend            # in mật khẩu sdms-backend → MQTT_PASSWORD trong .env.production của backend
sudo sh ./manage-device.sh add ESP32_IOT_01   # in mật khẩu thiết bị → IOT_MQTT_PASSWORD trong secrets.h
sudo sh ./install-certs.sh                    # chép chứng chỉ Let's Encrypt, bật listener TLS :8883
sudo ln -s "$(pwd)/install-certs.sh" /etc/letsencrypt/renewal-hooks/deploy/sdms-mosquitto.sh
gcloud compute firewall-rules create sdms-allow-mqtts --allow=tcp:8883   # mở cổng 8883 cho VM
```

Trong `.env.production` của backend đặt `MQTT_ENABLED=true`, `MQTT_URL=tcp://mosquitto:1883`,
`MQTT_USERNAME=sdms-backend`, `MQTT_PASSWORD=...`, rồi deploy. Workflow Deploy Backend tự khởi động `mosquitto`
khi đã có file `passwd`.

- Gỡ thiết bị: `sudo sh ./manage-device.sh remove <deviceId>`.
- Quyền topic (`acl`): thiết bị chỉ ghi `sdms/v1/devices/<deviceId>/up/+` và `status`, chỉ đọc `ack` của chính nó.
- Log broker được Fluentd ghi vào MongoDB `mqtt_broker_logs` (giữ 7 ngày).
- Quay về HTTP: `MQTT_ENABLED=false` ở backend và/hoặc `TRANSPORT_MODE = HTTP_ONLY` trong firmware.
