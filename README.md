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
