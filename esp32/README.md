# Hướng Dẫn Nạp Code & Vận Hành ESP32 - Đo Điện Nước Theo Giờ

Tài liệu này hướng dẫn nạp chương trình [dormitory_meter_esp32.ino](file:///d:/TAI_LIEU_HK9/KLTN/smart-dormitory-management-system/smart-dormitory-management-system-iot/esp32/dormitory_meter_esp32.ino) cho vi điều khiển ESP32 để đo và gửi dữ liệu điện nước về hệ thống SDMS lưu trữ trên MongoDB.

---

## 1. Chuẩn bị phần mềm trên máy tính

1. Tải và cài đặt **Arduino IDE** (phiên bản 2.x khuyến nghị) từ [arduino.cc](https://www.arduino.cc/en/software).
2. Thêm hỗ trợ bo mạch ESP32:
   - Vào **File** $\rightarrow$ **Preferences** $\rightarrow$ Dán URL sau vào ô *Additional boards manager URLs*:
     `https://raw.githubusercontent.com/espressif/arduino-esp32/gh-pages/package_esp32_index.json`
   - Vào **Tools** $\rightarrow$ **Board** $\rightarrow$ **Boards Manager...**, tìm kiếm `esp32` của Espressif Systems và nhấn **Install**.
3. Cài đặt thư viện **ArduinoJson**:
   - Vào **Sketch** $\rightarrow$ **Include Library** $\rightarrow$ **Manage Libraries...**
   - Tìm kiếm `ArduinoJson` (tác giả Benoit Blanchon) và nhấn **Install** (hỗ trợ cả phiên bản v6 hoặc v7).

---

## 2. Cấu hình thông tin trước khi nạp

Mở file `dormitory_meter_esp32.ino` trong Arduino IDE và chỉnh sửa các dòng đầu:

```cpp
// 1. Tên và mật khẩu WiFi
const char* WIFI_SSID     = "TÊN_WIFI_CỦA_BẠN";
const char* WIFI_PASSWORD = "MẬT_KHẨU_WIFI";

// 2. URL máy chủ IoT Service
// Lưu ý: Thay 192.168.1.15 bằng IP của máy tính chạy server IoT (xem bằng lệnh `ipconfig` trên Windows)
// KHÔNG dùng localhost vì ESP32 là thiết bị ngoại vi độc lập!
const char* SERVER_URL    = "http://192.168.1.15:8081/api/sdms/v1/iot/telemetry/hourly";

// 3. Thông tin phòng
const char* DEVICE_ID       = "ESP32-A205";
const char* ROOM_CODE       = "A205";
const char* BUILDING_CODE   = "A";
const int   FLOOR_NUMBER    = 2;
const int   OCCUPANTS_COUNT = 4;

// 4. Chế độ kiểm tra nhanh:
// TEST_MODE = true: Gửi mỗi 60 giây (để bạn xem kết quả trên MongoDB ngay)
// TEST_MODE = false: Gửi mỗi 3600 giây (1 giờ chuẩn thực tế)
#define TEST_MODE          true

// SIMULATION_MODE = true: Tự động giả lập chỉ số thực tế (chưa cần cắm cảm biến)
#define SIMULATION_MODE    true
```

---

## 3. Các bước nạp code cho ESP32

1. Cắm cáp Micro-USB/Type-C nối ESP32 vào cổng USB máy tính.
2. Trong Arduino IDE:
   - Chọn Board: **Tools** $\rightarrow$ **Board** $\rightarrow$ **esp32** $\rightarrow$ **ESP32 Dev Module** (hoặc board tương ứng bạn đang có).
   - Chọn Cổng COM: **Tools** $\rightarrow$ **Port** $\rightarrow$ Chọn cổng COM của ESP32 (ví dụ: `COM3`, `COM4`...).
   - Đặt Upload Speed: `921600` hoặc `115200`.
3. Nhấn nút **Upload** (mũi tên hướng sang phải `->`) trên thanh công cụ:
   - *Mẹo*: Nếu màn hình hiển thị `Connecting........_____.....`, hãy ấn giữ nút **BOOT** trên bo ESP32 1-2 giây rồi thả ra để ESP32 chuyển vào chế độ nạp flash.
4. Nạp xong: Mở **Tools** $\rightarrow$ **Serial Monitor**, chọn tốc độ **115200 baud**. Bạn sẽ thấy log kết nối WiFi, đồng bộ giờ NTP và gửi dữ liệu thành công kèm phản hồi từ IoT Service!

---

## 4. Đấu dây cảm biến thực tế (Khi triển khai phần cứng thật)

Khi bạn muốn đo số liệu thực tế thay vì dùng chế độ giả lập (`#define SIMULATION_MODE false`):

| Thiết bị cảm biến | Chân cảm biến | Chân ESP32 | Ghi chú |
| :--- | :--- | :--- | :--- |
| **Công tơ điện PZEM-004T** | VCC | 5V | Nguồn nuôi công tơ |
| | GND | GND | Nối mass chung |
| | RX | GPIO17 (TX2) | Giao tiếp UART |
| | TX | GPIO16 (RX2) | Giao tiếp UART |
| **Cảm biến lưu lượng nước (YF-S201)** | Dây đỏ (5V) | 5V / VIN | Nguồn cấp |
| | Dây đen (GND) | GND | Nối mass chung |
| | Dây vàng (Signal) | GPIO18 | Chân nhận xung ngắt interrupt |

---

## 5. Kiểm tra dữ liệu trong hệ thống

1. **Tra cứu qua API trực tiếp của IoT Service**:
   Dùng trình duyệt hoặc Postman gọi:
   ```http
   GET http://localhost:8081/api/sdms/v1/iot/telemetry/rooms/A205/recent
   ```
   Hệ thống sẽ trả về danh sách các bản ghi giờ mới nhất của phòng `A205` cho cả Điện và Nước.

2. **Kiểm tra trong MongoDB**:
   Mở MongoDB Compass hoặc terminal `mongosh`:
   ```javascript
   use smart_dormitory_management_system;
   db.electricity_hourly_readings.find().sort({ recordedAt: -1 }).pretty();
   db.water_hourly_readings.find().sort({ recordedAt: -1 }).pretty();
   ```
