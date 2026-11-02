# ESP32 đo điện nước theo giờ

Firmware [dormitory_meter_esp32.ino](dormitory_meter_esp32.ino) đọc công tơ PZEM-004T v3 và cảm biến nước YF-S201,
chốt số đo mỗi giờ (giờ Việt Nam), gửi về SDMS qua **MQTT/TLS** (chính) với **HTTPS** dự phòng, và phát hiện sự cố
quá tải/rò rỉ để gửi ngay.

## 1. Chuẩn bị

1. Arduino IDE 2.x, thêm board ESP32 của Espressif (đã kiểm tra với core **esp32 3.3.11**):
   *File → Preferences → Additional boards manager URLs*:
   `https://raw.githubusercontent.com/espressif/arduino-esp32/gh-pages/package_esp32_index.json`,
   rồi *Tools → Board → Boards Manager* cài `esp32`.
2. Thư viện **PZEM004Tv30** (Library Manager). MQTT dùng `esp-mqtt` có sẵn trong core, không cần cài thêm.

## 2. Cấu hình bí mật (`secrets.h`, không commit)

```bash
cp secrets.example.h secrets.h
```

Điền vào `secrets.h`:

| Khóa | Giá trị |
| --- | --- |
| `IOT_WIFI_SSID`, `IOT_WIFI_PASSWORD` | Wi-Fi phòng |
| `IOT_DEVICE_SECRET` | `IOT_DEVICE_KEY` của server (dùng cho HTTPS dự phòng) |
| `IOT_TLS_ROOT_CA` | Root CA của `sdms-server.duckdns.org` (Let's Encrypt: ISRG Root X1) |
| `IOT_MQTT_URI` | `mqtts://sdms-server.duckdns.org:8883` |
| `IOT_MQTT_PASSWORD` | Mật khẩu từ `sudo deploy/mosquitto/manage-device.sh add <DEVICE_ID>` trên server; **để trống = chỉ gửi HTTPS như trước** |

Thông tin phòng ở đầu `dormitory_meter_esp32.ino`: `DEVICE_ID` (phải trùng thiết bị đã đăng ký trong hệ thống và
username MQTT), `ROOM_CODE`, `BUILDING_CODE`, `FLOOR_NUMBER`.

Kênh gửi: `TRANSPORT_MODE`

| Giá trị | Hành vi |
| --- | --- |
| `MQTT_WITH_HTTPS_FALLBACK` (mặc định) | Gửi MQTT; không nhận ACK đúng hạn thì gửi HTTPS |
| `MQTT_ONLY` | Chỉ MQTT; lỗi thì giữ trong hàng đợi và thử lại sau 60 giây |
| `HTTP_ONLY` | Như firmware trước (quay về khi MQTT gặp sự cố) |

## 3. Nạp code

1. *Tools → Board → ESP32 Dev Module*, chọn cổng COM. Nếu báo thiếu bộ nhớ chương trình, chọn
   *Tools → Partition Scheme → Huge APP*.
2. Nhấn **Upload** (nếu kẹt ở `Connecting...` thì giữ nút **BOOT** 1–2 giây).
3. *Serial Monitor* 115200 baud: thấy `Kenh: MQTT + HTTPS du phong`, `[MQTT] Dang ket noi ...`, và mỗi giờ
   `[ACK] ESP32_IOT_01-<seq> ACCEPTED`.

Biên dịch bằng dòng lệnh (thư mục sketch phải trùng tên file `.ino`):

```bash
arduino-cli compile --fqbn esp32:esp32:esp32 dormitory_meter_esp32
```

## 4. Đảm bảo không mất dữ liệu

- **Hàng đợi Flash**: mọi bản ghi giờ (tối đa 24) và sự kiện sự cố (tối đa 4) được lưu Flash trước khi gửi, chỉ xóa
  khi server xác nhận: ACK MQTT `ACCEPTED/DUPLICATE/REJECTED` hoặc HTTPS 2xx (400/404/409/422 coi như bị từ chối).
  Đầy thì ghi đè bản cũ nhất.
- **Chống trùng**: mỗi bản tin có `messageId = <DEVICE_ID>-<sequenceNumber>` (số thứ tự lưu Flash). Gửi lại qua MQTT
  hay HTTPS đều được server xử lý đúng một lần.
- **Mất điện giữa giờ**: mốc đầu giờ (chỉ số kWh, lít nước, thời điểm) lưu Flash mỗi giờ. Có điện lại **trong cùng giờ**
  thì đo tiếp giờ đó (gắn cờ `DEVICE_RESTARTED`, AI không chấm giờ này). **Sang giờ khác** thì giờ bị gián đoạn không
  gửi theo giờ; khi chốt hóa đơn server vẫn tính đủ kWh theo chỉ số cộng dồn của PZEM (công tơ vẫn đếm khi ESP32 tắt
  nếu phòng còn điện). Nước dùng trong lúc ESP32 tắt không đo được.
- **Online/offline**: broker phát `offline` (LWT) khi thiết bị mất kết nối ~90 giây; thiết bị báo `online` khi kết nối lại.

## 5. Đấu dây

| Thiết bị | Chân thiết bị | Chân ESP32 |
| :--- | :--- | :--- |
| **PZEM-004T v3** | VCC / GND | 5V / GND |
| | RX | GPIO17 (TX2) |
| | TX | GPIO16 (RX2) |
| **YF-S201** | Đỏ / Đen | 5V / GND |
| | Vàng (tín hiệu) | GPIO27 |
| LED trạng thái | | GPIO2 |
