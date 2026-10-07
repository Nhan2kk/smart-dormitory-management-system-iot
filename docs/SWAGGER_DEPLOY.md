# Swagger AI và IoT trên domain deploy

Dùng cùng domain `sdms-server.duckdns.org` và Nginx đang phục vụ backend.
Swagger AI và IoT được **công khai, không cần mật khẩu, nhưng chỉ để xem tài liệu**:

| Service | Swagger UI | OpenAPI JSON |
| --- | --- | --- |
| Backend | `https://sdms-server.duckdns.org/api/sdms/v1/swagger-ui/index.html` | `https://sdms-server.duckdns.org/api/sdms/v1/v3/api-docs` |
| AI | `https://sdms-server.duckdns.org/ai/docs` (hoặc `/ai/redoc`) | `https://sdms-server.duckdns.org/ai/openapi.json` |
| IoT | `https://sdms-server.duckdns.org/iot/api/sdms/v1/swagger-ui/index.html` | `https://sdms-server.duckdns.org/iot/api/sdms/v1/v3/api-docs` |

Cách giữ an toàn khi không có mật khẩu:

- Nginx chỉ chuyển vào service các đường dẫn tài liệu ở bảng trên, và chỉ cho `GET`/`HEAD`.
  Mọi đường dẫn khác dưới `/ai/` và `/iot/` (tức là các API thật) trả `403`.
  Lý do: một số API AI/IoT chưa xác thực người dùng vì backend chỉ gọi chúng trong mạng nội bộ.
- Bản deploy ẩn nút **Try it out** (AI: `DOCS_TRY_IT_OUT=false`, IoT:
  `SWAGGER_TRY_IT_OUT_METHODS=none`, đặt sẵn trong `deploy/compose.stack.yml`).
  Khi chạy trên máy local, Swagger vẫn có nút này như bình thường.
- Port 8000/8081 chỉ mở trên `127.0.0.1` của VM; không cần domain mới hay mở port ra Internet.

Muốn thử gọi API AI/IoT, dùng Swagger local, Postman, hoặc `curl` ngay trên VM tới
`127.0.0.1:8000` / `127.0.0.1:8081`.

## 1. Deploy code AI và IoT

Đưa các thay đổi vào repository tương ứng rồi chạy trên VM:

```bash
cd /opt/sdms/smart-dormitory-management-system-ai
git pull --ff-only origin main
cd /opt/sdms/smart-dormitory-management-system-iot
git pull --ff-only origin main
sudo docker compose -f deploy/compose.stack.yml config --quiet
sudo docker compose -f deploy/compose.stack.yml build ai-service iot-service
sudo docker compose -f deploy/compose.stack.yml up -d --no-deps ai-service iot-service
```

Stack đặt cho AI `DOCS_ENABLED=true`, `ROOT_PATH=/ai`, `DOCS_TRY_IT_OUT=false`; cho IoT
`SWAGGER_TRY_IT_OUT_METHODS=none`. IoT bật Swagger mặc định; nếu `.env` IoT có
`SWAGGER_ENABLED=false`, đổi thành `true` rồi recreate container.
Khi chạy AI trực tiếp trên localhost, để `ROOT_PATH` trống; Swagger là `/docs`.
Các URL nội bộ giữa backend, AI và IoT giữ nguyên.

Kiểm tra service trước khi cấu hình Nginx:

```bash
curl --fail http://127.0.0.1:8000/openapi.json -o /tmp/sdms-ai-openapi.json
curl --fail http://127.0.0.1:8081/api/sdms/v1/v3/api-docs -o /tmp/sdms-iot-openapi.json
```

## 2. Thêm cấu hình vào Nginx hiện tại

Chép hai file snippet (file thứ hai là header dùng chung, được file thứ nhất include):

```bash
sudo install -d -m 755 /etc/nginx/snippets
sudo install -m 644 deploy/nginx/service-docs.conf /etc/nginx/snippets/sdms-service-docs.conf
sudo install -m 644 deploy/nginx/service-docs-proxy.conf /etc/nginx/snippets/sdms-service-docs-proxy.conf
```

Trong **server block HTTPS đang phục vụ `sdms-server.duckdns.org`**, thêm:

```nginx
include /etc/nginx/snippets/sdms-service-docs.conf;
```

Giữ cấu hình TLS, WebSocket và location backend hiện có. Dòng include phải nằm bên
trong `server { ... }`, không nằm trong `location` và không thêm vào vhost khác.

```bash
sudo nginx -t && sudo systemctl reload nginx
```

Nếu trước đây đã cài bản có mật khẩu: xóa các dòng `auth_basic` cũ (đã nằm trong file
snippet cũ, bị ghi đè khi chép file mới) và có thể xóa `/etc/nginx/sdms-service-docs.htpasswd`.

## 3. Kiểm tra

```bash
# Tài liệu: phải trả 200
curl -s -o /dev/null -w "%{http_code}\n" https://sdms-server.duckdns.org/ai/docs
curl -s -o /dev/null -w "%{http_code}\n" https://sdms-server.duckdns.org/ai/openapi.json
curl -s -o /dev/null -w "%{http_code}\n" https://sdms-server.duckdns.org/iot/api/sdms/v1/swagger-ui/index.html
curl -s -o /dev/null -w "%{http_code}\n" https://sdms-server.duckdns.org/iot/api/sdms/v1/v3/api-docs

# API thật qua domain: phải trả 403
curl -s -o /dev/null -w "%{http_code}\n" -X POST https://sdms-server.duckdns.org/ai/api/sdms/v1/health/live
curl -s -o /dev/null -w "%{http_code}\n" -X POST https://sdms-server.duckdns.org/iot/api/sdms/v1/iot/telemetry/rooms
```

Trong AI schema, `servers[0].url` phải là `/ai`. Trong IoT schema, server URL phải
là `https://sdms-server.duckdns.org/iot/api/sdms/v1`. Nếu Swagger báo không tải được
schema, kiểm tra `ROOT_PATH`, header `X-Forwarded-Prefix` và vị trí include Nginx.

Cơ chế prefix dựa trên tài liệu chính thức của
[FastAPI](https://fastapi.tiangolo.com/advanced/behind-a-proxy/) và
[springdoc](https://springdoc.org/faq.html).
