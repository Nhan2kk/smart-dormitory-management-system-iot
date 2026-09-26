# Kế hoạch triển khai AI đánh giá rủi ro IoT và cảnh báo sự cố

## 1. Thông tin tài liệu

- Dự án: Smart Dormitory Management System (SDMS)
- Phạm vi: Điện, nước, trạng thái thiết bị và cảnh báo sự cố phòng ký túc xá
- Thiết bị thật hiện tại: `ESP32_IOT_01`, phòng `A101`
- Thiết bị còn lại: dữ liệu mô phỏng phục vụ demo và kiểm thử
- Thành phần hiện có:
  - ESP32 + PZEM-004T + YF-S201
  - IoT service: Spring Boot, MongoDB
  - Backend chính: Spring Boot, PostgreSQL, MongoDB notification, WebSocket/STOMP
  - AI service: FastAPI
  - Frontend: React

## 2. Mục tiêu

Hệ thống sau khi hoàn thiện phải:

1. Nhận và lưu dữ liệu điện, nước từ thiết bị thật A101.
2. Giữ dữ liệu mô phỏng tách biệt hoàn toàn với dữ liệu thật.
3. Phát hiện sớm các tình huống:
   - Quá tải điện.
   - Sụt áp hoặc điện áp bất thường.
   - Tiêu thụ điện tăng đột biến.
   - Rò rỉ nước hoặc nước chảy bất thường ban đêm.
   - Tiêu thụ nước tăng đột biến.
   - Cảm biến lỗi hoặc dữ liệu không hợp lệ.
   - Thiết bị mất kết nối.
4. Tính `riskScore` trong khoảng `0.0-1.0` và giải thích nguyên nhân.
5. Tạo một sự cố có vòng đời rõ ràng: `OPEN -> ACKNOWLEDGED -> RESOLVED`.
6. Gửi thông báo đúng sinh viên trong phòng và đúng nhóm quản lý.
7. Không gửi trùng thông báo cho cùng một sự cố.
8. Không để model AI làm mất các cảnh báo an toàn cố định.
9. Có thể train lại, đánh giá, version và rollback model.

## 3. Quyết định kiến trúc

### 3.1. Kiến trúc tổng thể

```text
ESP32 A101
  |-- telemetry tổng hợp mỗi giờ --------------------|--> IoT Service
  |-- sự kiện nguy hiểm gửi ngay --------------------|        |
  |-- heartbeat 15 phút (không tạo telemetry) -------|        |
                                                            |-- MongoDB telemetry
                                                            |-- Rule Engine
                                                            |-- gọi AI Service /anomaly/predict
                                                            |-- Incident Outbox
                                                                      |
                                                                      v
Backend /internal/iot/incidents
  |-- tìm sinh viên theo phòng
  |-- tìm ADMIN + EMPLOYEE
  |-- NotifyService.createSystemNotify(...)
  |-- MongoDB notifications
  |-- WebSocket/STOMP
          |
          v
Frontend sinh viên và quản lý
```

### 3.2. Mô hình hybrid bắt buộc

Hệ thống sử dụng hai lớp phát hiện:

1. **Rule Engine** cho các ngưỡng an toàn đã biết.
2. **Machine Learning** cho hành vi bất thường so với lịch sử sử dụng của A101.

Điểm cuối cùng:

```text
finalRisk = max(ruleRisk, mlElectricRisk, mlWaterRisk, deviceHealthRisk)
```

Không lấy trung bình vì một cảnh báo nguy hiểm không được phép bị điểm thấp ở nhánh khác kéo xuống.

### 3.3. Tần suất gửi dữ liệu và bộ đệm ngoại tuyến

Firmware tiếp tục đo liên tục nhưng chỉ lưu một bản tổng hợp mỗi giờ. Để cảnh báo không bị trễ gần 60 phút, các rule an toàn chạy ngay trên ESP32/IoT service và phát `EMERGENCY` riêng khi vượt ngưỡng.

Mốc chốt hourly là `HH:00` theo giờ Việt Nam (`Asia/Ho_Chi_Minh`), dựa trên đồng hồ NTP chứ không dựa vào thời điểm ESP32 khởi động. `timestamp`/`intervalEnd` là mốc giờ vừa kết thúc; 29 phòng mô phỏng cũng sinh bản ghi cho chính mốc đó. ESP32 chỉ chốt khi đồng hồ hợp lệ; nếu Wi-Fi mất sau khi đã đồng bộ, vẫn chốt vào hàng đợi và gửi bù khi kết nối lại. Khoảng đầu tiên sau khi khởi động giữa giờ được gắn `PARTIAL_INTERVAL`; khoảng kéo dài do nhảy giờ/treo được gắn `LONG_INTERVAL`, không dùng các khoảng này để train baseline AI. Không cam kết HTTP đến server đúng tuyệt đối giây `00` vì độ trễ mạng và vòng lặp cảm biến.

Thiết kế mục tiêu:

| Luồng | Tần suất | Mục đích |
|---|---:|---|
| Đo nội bộ | Điện 2 giây, nước 1 giây | Tính min/max/average và rule tại thiết bị |
| Hourly telemetry | 1 giờ/lần | Bản ghi duy nhất dùng cho AI, thống kê, biểu đồ và hóa đơn |
| Emergency event | Gửi ngay khi rule kích hoạt | Quá tải, sụt áp nghiêm trọng, rò nước liên tục; không tạo thêm hourly telemetry |
| Recovery event | Gửi khi chỉ số ổn định trở lại | Hỗ trợ đóng sự cố nhất thời mà không cần chờ hết giờ |
| Heartbeat | 15 phút/lần | Chỉ cập nhật `lastSeenAt`, không append document telemetry |

**Khả năng chịu lỗi mất mạng (Offline Resilience):**
- Mạng Wi-Fi ký túc xá có thể mất kết nối. ESP32 lưu tối đa 24 bản tổng hợp hourly chưa gửi trong LittleFS/Preferences có wear-leveling và gửi bù khi có mạng, kèm `isBackfill: true`.
- Emergency/recovery event chưa gửi được cũng vào hàng đợi cục bộ, ưu tiên gửi trước telemetry khi Wi-Fi trở lại.
- Các biến cộng dồn của giờ hiện tại được checkpoint định kỳ để hạn chế mất số liệu khi ESP32 reset.
- Heartbeat không được đưa vào dataset và không tạo document mới; backend chỉ cập nhật một trường `lastSeenAt` trên thiết bị.

## 4. Nơi lưu dữ liệu

### 4.1. Kết luận lựa chọn và nguyên tắc SSOT (Single Source of Truth)

| Loại dữ liệu | Nơi lưu chính (SSOT) | Định dạng | Vai trò |
|---|---|---|---|
| Telemetry tổng hợp theo giờ | MongoDB của IoT service | `iot_hourly_telemetry` | SSOT dữ liệu đo phục vụ AI, thống kê và hóa đơn |
| Collection hourly cũ | MongoDB hiện tại | `electricity_hourly_readings`, `water_hourly_readings` | Giữ tạm trong giai đoạn migration; không double-write lâu dài |
| Metadata thiết bị/phòng/người dùng | PostgreSQL backend | Relational tables | Master data danh mục ký túc xá |
| **Sự cố IoT (Incidents)** | **PostgreSQL backend (SSOT duy nhất)** | Relational table `iot_incidents` | **Nguồn chân lý duy nhất** quản lý vòng đời sự cố, gán người xử lý, trạng thái và lịch sử kiểm toán |
| Detection + delivery outbox | MongoDB IoT service | `iot_alert_deliveries` | Một document atomic chứa kết quả phát hiện và trạng thái gửi; không sở hữu vòng đời incident |
| Notification | MongoDB backend hiện tại | `notifies` | Thông báo gửi tới sinh viên và quản lý |
| Dataset dùng train | Object storage / Google Drive | Parquet nén Snappy/Zstandard | Snapshot dữ liệu bất biến phục vụ huấn luyện |
| Model đã train | Object storage / Google Drive | `.joblib` hoặc `.onnx` + manifest JSON | Artifact mô hình kèm version và checksum |
| Metadata model | MongoDB `model_versions` hoặc MLflow | Version, metric, threshold, checksum | Theo dõi phiên bản và cấu hình active |

> [!IMPORTANT]
> **Nguyên tắc SSOT cho Sự cố (Incidents):**
> - **PostgreSQL trên Backend chính là nơi duy nhất sở hữu trạng thái sự cố.** Mọi hành động của con người (Acknowledge, Resolve, ghi chú xử lý) chỉ cập nhật vào PostgreSQL.
> - IoT Service chỉ đóng vai trò **Bộ phát hiện (Detector)**: Khi phát hiện bất thường, đẩy sự cố sang Backend chính qua Outbox. IoT Service không lưu bản sao vòng đời để tránh tình trạng đồng bộ 2 chiều (2-way sync) gây lệch pha dữ liệu.


### 4.2. Google Colab có phải nơi lưu dữ liệu không?

Không. Google Colab là môi trường chạy notebook và GPU/CPU tạm thời, không phải cơ sở dữ liệu và không phải kho lưu trữ lâu dài.

Colab chỉ nên:

1. Đọc một snapshot dữ liệu Parquet.
2. Tiền xử lý và train model.
3. Sinh báo cáo đánh giá.
4. Xuất model và manifest trở lại kho lưu trữ.

Không nên:

- Ghi telemetry trực tiếp liên tục vào Colab.
- Xem ổ đĩa runtime Colab là nơi lưu dữ liệu gốc.
- Cho notebook giữ username/password MongoDB production.
- Kết nối MongoDB production công khai để Colab truy vấn trực tiếp.

### 4.3. Phương án phù hợp đồ án hiện tại

**Giai đoạn đồ án, chi phí thấp:**

- MongoDB lưu dữ liệu vận hành.
- Script export tạo file Parquet theo tháng.
- File Parquet được lưu trong Google Drive riêng của đồ án.
- Colab mount Google Drive để train.
- Model sau train được lưu lại Drive và import vào AI service.

**Giai đoạn triển khai thật hoặc dữ liệu lớn:**

- MongoDB lưu dữ liệu gần đây và phục vụ API.
- Amazon S3, Google Cloud Storage hoặc MinIO lưu Parquet/model.
- Colab hoặc máy train chỉ đọc snapshot từ object storage.
- Không dùng Google Drive như data lake production.

Backend lưu trên EC2 thì ưu tiên S3; triển khai GCP thì ưu tiên Google Cloud Storage. Code export nên dùng một interface object storage để không phụ thuộc nhà cung cấp.

### 4.4. Ước lượng dung lượng

Với một bản ghi tổng hợp mỗi giờ:

```text
8.760 bản ghi/năm/thiết bị
262.800 bản ghi/năm/30 thiết bị
```

Nếu một document khoảng 3-5 KB, 30 thiết bị tạo khoảng 0,8-1,3 GB dữ liệu thô/năm; cộng index và overhead vẫn chỉ khoảng 1-2 GB/năm. Emergency event phát sinh thưa nên không làm thay đổi đáng kể dung lượng. Google Drive 400 GB đủ lưu nhiều năm snapshot Parquet, model và báo cáo của đồ án.

### 4.5. Chính sách lưu giữ

| Dữ liệu | Retention đề xuất |
|---|---:|
| Hourly telemetry trong MongoDB | Tối thiểu 5 năm |
| Incident | Không tự xóa; lưu phục vụ kiểm toán |
| Notification | Theo chính sách hiện tại của backend |
| Parquet snapshot | Lưu theo năm/tháng, không ghi đè |
| Model artifact | Giữ toàn bộ model đã production hóa |

Nếu áp dụng TTL về sau, chỉ xóa telemetry sau khi export Parquet thành công và xác minh checksum.

## 5. Schema telemetry chuẩn

Collection mục tiêu là `iot_hourly_telemetry`, mỗi thiết bị chỉ có tối đa một document cho một giờ. Hai collection hourly hiện tại được giữ tạm để migration API/dashboard, sau đó ngừng double-write để tránh phình dữ liệu.

### 5.1. Document mẫu

```json
{
  "schemaVersion": 1,
  "readingId": "ESP32_IOT_01:2026-09-25T03:00:00Z:1h",
  "deviceId": "ESP32_IOT_01",
  "roomCode": "A101",
  "buildingCode": "A",
  "floor": 1,
  "occupantsCount": 4,
  "dataSource": "REAL",
  "intervalType": "HOURLY",
  "intervalStart": "2026-09-25T02:00:00Z",
  "intervalEnd": "2026-09-25T03:00:00Z",
  "recordedAt": "2026-09-25T03:00:00Z",
  "receivedAt": "2026-09-25T03:00:02Z",
  "sequenceNumber": 12881,
  "firmwareVersion": "v1.3.0",
  "network": {
    "rssiDbm": -61,
    "ipAddress": "192.168.1.150"
  },
  "electricity": {
    "startKwh": 120.125,
    "endKwh": 120.998,
    "consumptionKwh": 0.873,
    "peakPowerW": 1850.0,
    "avgPowerW": 876.0,
    "minVoltageV": 215.2,
    "avgVoltageV": 220.7,
    "maxVoltageV": 225.1,
    "maxCurrentA": 8.4,
    "avgCurrentA": 4.0,
    "frequencyHz": 50.0,
    "powerFactor": 0.94,
    "sampleCount": 1800,
    "sensorReadOk": true
  },
  "water": {
    "startM3": 8.1201,
    "endM3": 8.1635,
    "consumptionM3": 0.0434,
    "consumptionLiters": 43.4,
    "activeSeconds": 1284,
    "activeMinutes": 21.4,
    "avgFlowRateLpm": 2.43,
    "peakFlowRateLpm": 5.20,
    "pulseCount": 19530,
    "sampleCount": 3600,
    "sensorReadOk": true
  },
  "context": {
    "hourOfDay": 10,
    "dayOfWeek": 5,
    "isWeekend": false
  },
  "quality": {
    "isComplete": true,
    "clockSynchronized": true,
    "duplicate": false,
    "outOfOrder": false,
    "missingRatio": 0.0,
    "deviceRoomMismatch": false
  },
  "riskProcessing": {
    "status": "PENDING",
    "processedAt": null,
    "modelVersion": null,
    "lastError": null
  }
}
```

### 5.2. Thuộc tính bắt buộc

#### Nhận diện và thời gian

| Thuộc tính | Kiểu | Bắt buộc | Ý nghĩa |
|---|---|---:|---|
| `schemaVersion` | integer | Có | Cho phép thay đổi payload về sau |
| `readingId` | string | Có | Idempotency key, unique |
| `deviceId` | string | Có | **Mã thiết bị (Khóa định danh chính)** |
| `roomCode` | string | Tham khảo | Phòng gửi từ firmware (cần server thẩm định) |
| `dataSource` | enum | Có | `REAL` hoặc `SIMULATED` |
| `intervalType` | enum | Có | `HOURLY`; `EMERGENCY` dùng contract sự kiện riêng, không trộn vào tập telemetry train |
| `intervalStart` | instant UTC | Có | Đầu khoảng đo |
| `intervalEnd` | instant UTC | Có | Cuối khoảng đo |
| `recordedAt` | instant UTC | Có | Thời điểm thiết bị chốt số liệu |
| `receivedAt` | instant UTC | Có | Thời điểm server nhận |
| `sequenceNumber` | long | Có | Phát hiện mất, trùng hoặc đảo thứ tự gói tin |
| `riskProcessing.status` | enum | Có | `PENDING`, `PROCESSING`, `PROCESSED`, `RETRY`, giúp phục hồi nếu service crash sau khi lưu telemetry |

#### Điện

| Thuộc tính | Đơn vị | Bắt buộc |
|---|---:|---:|
| `startKwh` | kWh | Có |
| `endKwh` | kWh | Có |
| `consumptionKwh` | kWh/khoảng | Có |
| `peakPowerW` | W | Có |
| `avgPowerW` | W | Có |
| `minVoltageV` | V | Có |
| `avgVoltageV` | V | Có |
| `maxVoltageV` | V | Nên thêm |
| `maxCurrentA` | A | Có |
| `avgCurrentA` | A | Nên thêm |
| `frequencyHz` | Hz | Nên thêm |
| `powerFactor` | 0-1 | Nên thêm |
| `sampleCount` | count | Có |
| `sensorReadOk` | boolean | Có |

#### Nước

| Thuộc tính | Kiểu / Đơn vị | Bắt buộc | Ý nghĩa kỹ thuật |
|---|---|---:|---|
| `startM3` | decimal (m3) | Có | Chỉ số đầu khoảng |
| `endM3` | decimal (m3) | Có | Chỉ số cuối khoảng |
| `consumptionM3` | decimal (m3) | Có | Tiêu thụ m3 |
| `consumptionLiters` | decimal (lít) | Có | Tiêu thụ quy đổi lít |
| `activeSeconds` | **integer (giây)** | **Có** | **Dữ liệu đo gốc từ cảm biến đếm xung YF-S201** |
| `activeMinutes` | decimal (phút) | Có | Feature dẫn xuất = `activeSeconds / 60.0` |
| `avgFlowRateLpm` | decimal (L/phút) | Có | Lưu lượng trung bình khi có dòng chảy |
| `peakFlowRateLpm` | decimal (L/phút) | Có | Lưu lượng đỉnh trong khoảng |
| `pulseCount` | integer | Nên thêm | Tổng số xung đo được |
| `sampleCount` | count | Có | Số lần đọc cảm biến trong khoảng |
| `sensorReadOk` | boolean | Có | Trạng thái cảm biến hoạt động bình thường |

DTO hourly mục tiêu dùng `activeSeconds` kiểu integer làm dữ liệu gốc và `activeMinutes` kiểu decimal làm giá trị dẫn xuất. DTO hiện tại dùng `Integer activeMinutes` cần được migration khi triển khai schema mới.

### 5.3. Nguyên tắc xác thực Master Data & Zero-Trust từ ESP32

ESP32 hiện tại hard-code `roomCode=A101` và `occupantsCount=4`. **Server tuyệt đối không tin tưởng hoàn toàn dữ liệu này làm master data**:
1. **Tra cứu phần cứng:** Server dùng `deviceId` để tra cứu trong bảng thiết bị `iot_devices` của PostgreSQL để xác nhận thiết bị thực sự đang được gán cho phòng nào.
2. **Số người thực tế:** Server truy vấn bảng hợp đồng sinh viên / xếp phòng hiện hành để lấy `occupantsCount` chính xác tại thời điểm nhận gói tin, không lấy con số tĩnh do ESP32 tự khai báo.
3. **Phát hiện sai lệch:** Nếu `deviceId` được hệ thống gán cho phòng `A101` nhưng payload gửi lên là `A102` (do đổi vị trí cắm thiết bị hoặc nạp nhầm firmware) $\rightarrow$ server ghi nhận cờ `quality.deviceRoomMismatch = true`, từ chối hoặc chuyển vào hàng đợi kiểm tra, không để dữ liệu sai làm ô nhiễm thống kê phòng.


#### Chất lượng và thiết bị

| Thuộc tính | Mục đích |
|---|---|
| `firmwareVersion` | Truy vết thay đổi thuật toán đo |
| `rssiDbm` | Nhận diện mạng yếu và mất kết nối |
| `clockSynchronized` | Loại dữ liệu sai thời gian |
| `missingRatio` | Loại cửa sổ thiếu nhiều sample |
| `duplicate` | Chống học lặp dữ liệu |
| `outOfOrder` | Phát hiện gói đến sai thứ tự |

## 6. Schema feature dùng để train

Không train trực tiếp trên document thô. Mỗi lần export phải tạo một bảng feature có schema cố định.

### 6.1. Feature gốc

```text
consumptionKwh
peakPowerW
avgPowerW
minVoltageV
avgVoltageV
maxVoltageV
maxCurrentA
avgCurrentA
frequencyHz
powerFactor
consumptionLiters
activeMinutes
avgFlowRateLpm
peakFlowRateLpm
rssiDbm
occupantsCount
```

### 6.2. Feature thời gian

```text
hourOfDay
dayOfWeek
isWeekend
hourSin = sin(2*pi*hour/24)
hourCos = cos(2*pi*hour/24)
daySin = sin(2*pi*dayOfWeek/7)
dayCos = cos(2*pi*dayOfWeek/7)
```

### 6.3. Feature dẫn xuất

```text
powerPeakToAvgRatio
voltageDeviationFrom220
electricityPerOccupant
waterPerOccupant
flowPeakToAvgRatio
electricityRollingMean3h
electricityRollingMean6h
electricityRollingMean24h
electricityRollingMean168h
electricityRollingStd24h
electricityZScore24h
waterRollingMean3h
waterRollingMean6h
waterRollingMean24h
waterRollingMean168h
waterRollingStd24h
waterZScore24h
sameHourPreviousDayElectricity
sameHourPreviousWeekElectricity
sameHourPreviousDayWater
sameHourPreviousWeekWater
consecutiveWaterActiveWindows
minutesSinceLastTelemetry
```

Hậu tố `3h`, `24h`, `168h` là thời lượng thật, tương ứng 3, 24 và 168 bản ghi hourly trước đó. Tất cả rolling feature tại thời điểm `t` chỉ được dùng dữ liệu trước `t`; tuyệt đối không để dữ liệu tương lai lọt vào feature.

## 7. Nhãn sự cố

### 7.1. Nhóm nhãn

```text
NORMAL
OVERLOAD
VOLTAGE_DROP
VOLTAGE_SPIKE
ELECTRICITY_ABNORMAL_HIGH
LEAK_SUSPECTED
WATER_ABNORMAL_HIGH
SENSOR_ERROR
DEVICE_OFFLINE
UNKNOWN_ANOMALY
```

### 7.2. Nguồn nhãn

Mỗi label phải có `labelSource`:

| Nguồn | Ý nghĩa | Có dùng đánh giá production? |
|---|---|---:|
| `RULE` | Sinh tự động từ rule | Chỉ dùng bootstrap |
| `SIMULATION` | Tạo bởi simulator | Chỉ dùng test/demo |
| `MODEL` | Model dự đoán | Không phải ground truth |
| `HUMAN_CONFIRMED` | Quản lý xác nhận | Có |
| `HUMAN_REJECTED` | Quản lý xác nhận cảnh báo sai | Có |

Schema feedback:

```json
{
  "incidentId": "...",
  "readingId": "...",
  "predictedType": "LEAK_SUSPECTED",
  "confirmedType": "LEAK_SUSPECTED",
  "isTrueIncident": true,
  "labelSource": "HUMAN_CONFIRMED",
  "confirmedBy": "user-id",
  "confirmedAt": "2026-09-25T03:20:00Z",
  "note": "Van lavabo bị hở"
}
```

## 8. Rule Engine giai đoạn đầu

Giữ các luật hiện có và chuyển chúng sang cấu hình thay vì hard-code lâu dài.

| Rule | Điều kiện ban đầu | Risk | Mức | Căn cứ kỹ thuật thực tế |
|---|---|---:|---|---|
| Quá tải điện | `peakPowerW >= overloadPowerW` (mặc định 2200 W) | 0.95 | DANGER | Căn cứ theo Aptomat (MCB 10A ~ 2200 W) phòng A101, tiết diện dây dẫn và quy định PCCC ký túc xá |
| Sụt áp nghiêm trọng | `minVoltageV < voltageDangerMinV` (mặc định 190 V) | 0.90 | DANGER | Bảo vệ tuổi thọ thiết bị điện (máy lạnh, tủ lạnh) |
| Sụt áp cảnh báo | `190 <= minVoltageV < 200` | 0.72 | WARNING | Giám sát chất lượng điện lưới |
| Rò nước ban đêm | 01:00-05:00, chảy >= 45 phút và > 5 lít | 0.90 | DANGER | Khung giờ sinh viên ngủ, nước chảy liên tục là dấu hiệu hỏng van |
| Nước tăng cao | `consumptionLiters >= 500` mỗi giờ | 0.75 | WARNING | Vượt đỉnh tiêu thụ thông thường của phòng 4 người |
| Sensor điện lỗi | Không có sample hợp lệ liên tục theo ngưỡng cấu hình hoặc emergency sensor event | 0.80 | WARNING | Lỗi module PZEM-004T hoặc đứt dây tín hiệu |
| Sensor nước lỗi | Pulse/flow không hợp lý hoặc không có sample | 0.75 | WARNING | Lỗi cảm biến cánh quạt YF-S201 |
| Thiết bị offline | Không có heartbeat > 30 phút | 0.80 | WARNING | Mất nguồn hoặc rớt mạng Wi-Fi kéo dài; heartbeat chỉ update `lastSeenAt` |

**Cấu hình tham số hóa (Externalized Configuration):**
Ngưỡng quá tải không được xem là hằng số chuẩn chung cho mọi ký túc xá. Tất cả tham số phải được khai báo trong file cấu hình `application.yml` (hoặc bảng cấu hình DB) để linh hoạt điều chỉnh theo từng loại phòng/cầu dao:

```yaml
app:
  iot:
    risk:
      overload-power-w: 2200          # Tương ứng MCB 10A phòng A101 (nếu phòng dùng MCB 16A -> chỉnh 3500W)
      voltage-danger-min-v: 190
      voltage-warning-min-v: 200
      night-leak-start-hour: 1
      night-leak-end-hour: 5
      night-leak-min-minutes: 45
      night-leak-min-liters: 5.0
```


## 9. Chiến lược model

### 9.1. Model phiên bản đầu và Tầng giải thích (Explainable AI - XAI)

Không dùng LSTM/Transformer ở giai đoạn đầu vì chỉ có một thiết bị thật và ít dữ liệu sự cố.

Sử dụng:

1. `RobustScaler` để giảm ảnh hưởng outlier.
2. Một Isolation Forest cho điện (`electricity_model.joblib`).
3. Một Isolation Forest cho nước (`water_model.joblib`).
4. Seasonal baseline theo cùng giờ/ngày để bổ trợ khả năng phát hiện và giải thích.

Hai model riêng giúp biết bất thường đến từ điện hay nước và tránh feature nước làm loãng sự cố điện.

**Cơ chế sinh lý do cảnh báo (`reasons`):**
Bản thân Isolation Forest chỉ trả về điểm bất thường vô hướng (anomaly score), không tự sinh ra câu giải thích. Hệ thống bổ sung **Tầng suy luận thuộc tính đóng góp (Feature Attribution Layer)**:
- Khi `riskScore >= 0.70`, hệ thống so sánh vector feature tại thời điểm $t$ với phân phối chuẩn của cùng khung giờ trong tuần (`hourOfDay`, `dayOfWeek`).
- Tính $Z\text{-score} = \frac{x_i - \mu_{h}}{\sigma_{h}}$ cho từng feature chính (công suất đỉnh, dòng điện max, độ sụt áp, lưu lượng nước, số phút xả nước).
- Lọc Top 2-3 feature có độ lệch lớn nhất ($Z\text{-score} > 2.5$ hoặc vượt percentile 95) và ánh xạ sang template thông báo tiếng Việt:
  - `activeMinutes` ban đêm cao $\rightarrow$ *"Nước chảy liên tục trong khung giờ ban đêm"*.
  - `avgFlowRateLpm` tăng vọt $\rightarrow$ *"Lưu lượng nước cao hơn nhiều so với nền cùng khung giờ"*.
  - `peakPowerW` cao bất thường $\rightarrow$ *"Công suất tải tăng đột biến so với thói quen sử dụng"*.
  - `minVoltageV` giảm sâu $\rightarrow$ *"Điện áp lưới sụt giảm dưới ngưỡng an toàn"*.

### 9.2. Khi nào chuyển sang supervised learning?

Chỉ chuyển khi có đủ label do con người xác nhận, ví dụ:

- Tối thiểu vài trăm sự cố/điểm bất thường đã review.
- Mỗi loại quan trọng có đủ mẫu để train/test.
- Có cả cảnh báo đúng và cảnh báo sai.

Khi đủ dữ liệu, ưu tiên XGBoost/LightGBM hoặc Random Forest vì:

- Phù hợp dữ liệu bảng.
- Dễ giải thích feature importance/SHAP value.
- Nhẹ hơn deep learning.
- Dễ đóng gói và chạy CPU.

### 9.3. Chiến lược Cold-Start, Bootstrap dữ liệu và Quy tắc huấn luyện Isolation Forest

Trong thực tế làm đồ án/KLTN, không thể chờ 2-3 tháng chỉ để cắm thiết bị gom dữ liệu thật rồi mới làm AI. Tuy nhiên, việc chuẩn bị dữ liệu phải tuân thủ nghiêm ngặt lý thuyết Machine Learning:

1. **Nguyên tắc cốt lõi của Isolation Forest:**
   - Isolation Forest là thuật toán **Học không giám sát (Unsupervised Anomaly Detection)**, hoạt động trên tiền đề: *Điểm bất thường là thiểu số và nằm cách biệt phân phối*.
   - **Tập train Isolation Forest CHỈ được chứa dữ liệu bình thường** (hoặc dữ liệu thô có tỷ lệ bất thường tự nhiên rất nhỏ $< 1\%$).
   - **TUYỆT ĐỐI KHÔNG** đưa dữ liệu sự cố mô phỏng vào tập train để "cân bằng nhãn" (vì làm vậy sẽ làm dày đặc các điểm bất thường, khiến cây cô lập coi sự cố là dữ liệu bình thường).
   - Khái niệm "cân bằng nhãn" chỉ áp dụng trong tương lai khi có đủ dữ liệu thực tế và chuyển sang mô hình có giám sát (**Supervised Learning** như XGBoost / Random Forest).
   - **Dữ liệu sự cố mô phỏng chỉ được dùng ở:** Tập Validation (hiệu chỉnh ngưỡng threshold), Tập Test (đánh giá Recall/Precision) và Kịch bản Demo.

2. **Quy trình Bootstrap cho KLTN (2-3 tuần dữ liệu thật):**
   - Cắm ESP32 thật tại phòng A101 trong **2–3 tuần** để ghi nhận khoảng 336-504 bản ghi hourly. Khối lượng này chưa đủ đại diện dài hạn nhưng đủ hiệu chỉnh dải vật lý ban đầu: công suất thiết bị thật, lưu lượng nước và phân phối sử dụng theo giờ.
   - **Physics-Informed Synthetic Data (Tập phụ trợ):**
     - Sinh thêm dữ liệu *bình thường* mở rộng dựa trên phân phối thiết bị thật của A101 để làm dày tập train.
     - Sinh các kịch bản sự cố vật lý (rò rỉ nước từ từ, quá tải MCB, sụt áp) dành riêng cho tập **Validation & Test**.

3. **Định vị đúng đắn trong Khóa luận tốt nghiệp (PoC vs Production):**
   - 2–3 tuần hourly data kết hợp `synthetic_normal` chỉ đủ chứng minh một **Proof of Concept (PoC)** kỹ thuật. Mục tiêu dữ liệu thật tiếp theo là tối thiểu 2-3 tháng (1.440-2.160 điểm hourly) trước khi tin cậy baseline theo tuần/tháng.
   - Nhưng 2–3 tuần **chưa thể bao quát các biến động dài hạn**: chu kỳ tháng (hóa đơn, gửi xe), mùa thi (sinh viên thức khuya học bài), nghỉ lễ (phòng trống), thời tiết giao mùa, biến động số người ở.
   - Trong báo cáo Khóa luận phải khẳng định rõ: *Model v1 là Proof of Concept (PoC) được bootstrap từ 2–3 tuần dữ liệu thật; hệ thống được thiết kế để liên tục thích nghi (Continuous Adaptation) khi tích lũy thêm dữ liệu dài hạn, không tuyên bố sai rằng đây là model production ổn định dài hạn.*
   - **Tập test nghiệm thu cuối cùng bắt buộc phải tách riêng hai bảng kết quả: Bảng đánh giá trên dữ liệu `REAL` và Bảng đánh giá trên dữ liệu `SIMULATED`.**

### 9.4. Bộ sinh dữ liệu gần thực tế (Physics-Informed Synthetic Generator)

Bộ sinh không tạo từng cột bằng số ngẫu nhiên độc lập. Nó mô phỏng trạng thái thiết bị, sự kiện sử dụng nước và lịch sinh hoạt ở độ phân giải phút, sau đó tổng hợp đúng một bản ghi hourly có cùng schema với A101.

#### 9.4.1. Hồ sơ phòng và lịch sinh hoạt

- Cấu hình mặc định: phòng A101 có 4 sinh viên.
- Ngày thường có các trạng thái `SLEEPING`, `AT_SCHOOL`, `IN_ROOM`, `AWAY`; cuối tuần tăng xác suất ở phòng.
- Mức sử dụng cao thường nằm ở 06:00-08:00, 11:00-14:00 và 18:00-24:00.
- Có profile mùa nóng, mùa thi, nghỉ lễ và phòng vắng để distribution không quá đều.
- Mỗi lần sinh dữ liệu phải lưu `simulationSeed`, `profileVersion` và `scenarioId` để tái lập được.

#### 9.4.2. Mô phỏng điện theo trạng thái thiết bị

| Thiết bị | Công suất tham khảo | Quy luật hoạt động |
|---|---:|---|
| Đèn | 15-60 W | Chủ yếu buổi tối |
| Quạt | 40-80 W | Trưa/tối, phụ thuộc profile nhiệt độ |
| Laptop | 45-120 W | Phiên 30-240 phút |
| Sạc điện thoại | 5-25 W | Phiên ngắn, nhiều lần/ngày |
| Tủ lạnh mini | 60-150 W | Chu kỳ bật/tắt cả ngày |
| Ấm siêu tốc | 1.200-1.800 W | 2-5 phút/lần |
| Máy sấy tóc | 800-1.500 W | 5-15 phút/lần |
| Điều hòa nếu profile có | 700-1.500 W | Phụ thuộc giờ và nhiệt độ |

Mỗi thiết bị có state machine `OFF -> STARTING -> RUNNING -> OFF`. Công thức vật lý tối thiểu:

```text
activePowerW = tổng công suất thiết bị đang RUNNING
currentA = activePowerW / (voltageV * powerFactor)
energyKwh += activePowerW * durationHours / 1000
```

Sau một giờ, generator tính `startKwh`, `endKwh`, `consumptionKwh`, `peakPowerW`, `avgPowerW`, điện áp min/avg/max, dòng điện max/avg, tần số, power factor và sample count. Luôn giữ các bất biến `endKwh >= startKwh` và `consumptionKwh ≈ endKwh - startKwh`.

#### 9.4.3. Mô phỏng nước theo sự kiện

| Sự kiện | Lưu lượng tham khảo | Thời lượng |
|---|---:|---:|
| Rửa tay | 2-5 L/phút | 10-60 giây |
| Đánh răng | 1-4 L/phút | 1-3 phút |
| Tắm | 5-10 L/phút | 5-20 phút |
| Xả bồn cầu | 4-10 lít/lần | Ngắn |
| Giặt/vệ sinh | 3-8 L/phút | 5-20 phút |

```text
consumptionLiters = tổng(flowRateLpm * activeMinutes)
endM3 = startM3 + consumptionLiters / 1000
```

Generator tổng hợp `activeSeconds`, `activeMinutes`, flow average/peak, pulse count và sample count theo giờ.

#### 9.4.4. Nhiễu cảm biến và lỗi truyền thông

Synthetic data phải có nhiễu trong giới hạn phần cứng: sai số điện áp/công suất, nhiễu pulse, sample bị thiếu, gói gửi trễ, Wi-Fi gián đoạn, NTP lệch nhẹ, sensor `NaN`, ESP32 reset và công tơ reset. Không được tạo nhiễu vượt đặc tính cảm biến chỉ để làm dataset đa dạng.

#### 9.4.5. Scenario bất thường

- Điện: quá tải do nhiều tải lớn cùng lúc, sụt/tăng áp, tải cao kéo dài, sensor đứng giá trị, công tơ reset.
- Nước: rò nhỏ 0,1-0,5 L/phút kéo dài, rò lớn 2-6 L/phút, nước chảy ban đêm, van kẹt, pulse bất thường.
- Thiết bị: heartbeat mất, gói trùng, gói đến sai thứ tự.

Mỗi scenario có ground truth riêng gồm `scenarioId`, `label`, `severity`, `startAt`, `endAt`, `simulationSeed` và `dataSource=SIMULATED`.

#### 9.4.6. Quy mô và tỷ lệ sử dụng

- Sinh 6-12 tháng hourly data, tương ứng 4.320-8.760 dòng cho A101.
- Giai đoạn đầu, train set có thể gồm 40-60% `real_normal` và 40-60% `synthetic_normal`; khi dữ liệu thật tăng thì giảm dần synthetic.
- `synthetic_anomalies` tuyệt đối không vào train Isolation Forest; chỉ dùng validation, test và demo.
- 29 phòng mô phỏng không được ghép trực tiếp vào model cá thể A101 nếu chưa chuẩn hóa profile phòng.
- Báo cáo metric trên `REAL` và `SIMULATED` thành hai bảng riêng.

### 9.5. Khả năng mở rộng cho nhiều phòng (Multi-room Scalability)

- **Giai đoạn Đồ án (Proof of Concept):** Huấn luyện mô hình cá thể hóa riêng cho phòng `A101` (`a101-risk-v1`) để chứng minh AI có khả năng học được đặc thù tiêu thụ riêng của từng phòng.
- **Kiến trúc mở rộng khi triển khai toàn KTX (30-200 phòng):** Không huấn luyện riêng từng model cho mỗi phòng vì sẽ gây tràn bộ nhớ RAM của AI service. Giải pháp mở rộng:
  - **Phân cụm phòng (Room Profiling / Clustering):** Gom các phòng có cùng cấu hình thành từng nhóm (ví dụ: Cụm phòng 4 người có máy lạnh, Cụm phòng 8 người dùng quạt, Cụm phòng dịch vụ).
  - **Feature Normalization theo đầu người:** Chuẩn hóa các chỉ số tiêu thụ theo số lượng sinh viên (`electricityPerOccupant = consumptionKwh / occupantsCount`) để dùng chung một Base Model cho cả cụm phòng.



## 10. Quy trình tạo dataset

### 10.1. Export

Tạo script:

```text
smart-dormitory-management-system-ai/scripts/iot/export_telemetry.py
```

Input:

```text
--device-id ESP32_IOT_01
--source REAL
--from 2026-10-01
--to 2026-12-31
--interval 1h
```

Output:

```text
datasets/iot/schema_v1/device=ESP32_IOT_01/year=2026/month=10/part-000.parquet
datasets/iot/schema_v1/device=ESP32_IOT_01/year=2026/month=11/part-000.parquet
datasets/iot/schema_v1/device=ESP32_IOT_01/year=2026/month=12/part-000.parquet
```

Mỗi export tạo manifest:

```json
{
  "datasetVersion": "a101-2026q4-v1",
  "schemaVersion": 1,
  "source": "REAL",
  "deviceIds": ["ESP32_IOT_01"],
  "from": "2026-10-01T00:00:00Z",
  "to": "2027-01-01T00:00:00Z",
  "rowCount": 26496,
  "excludedRows": 31,
  "checksum": "sha256:...",
  "createdAt": "..."
}
```

### 10.2. Làm sạch

Loại khỏi tập train bình thường nếu:

- Với nhánh `real_normal`: loại `dataSource != REAL`. Với nhánh `synthetic_normal`: chỉ nhận dữ liệu từ generator/version đã được duyệt và không trộn anomaly scenario.
- `sensorReadOk = false`.
- `clockSynchronized = false`.
- `missingRatio > 0.2`.
- Bản ghi trùng `readingId`.
- `endKwh < startKwh` mà không có cờ reset công tơ.
- `endM3 < startM3` mà không có cờ reset.
- Giá trị vật lý âm hoặc vượt giới hạn cảm biến.
- Bản ghi đang nằm trong incident đã được xác nhận.

Không âm thầm thay outlier thành giá trị bình thường. Giữ dữ liệu gốc bất biến, chỉ tạo cờ quality và dataset clean riêng.

### 10.3. Cấu trúc phân vùng Dataset vật lý

Để tránh nhầm lẫn hoặc vô tình đưa dữ liệu sự cố mô phỏng vào tập train của Isolation Forest, cấu trúc thư mục dataset phải được phân tách vật lý rõ ràng:

```text
datasets/
├── train/
│   ├── real_normal/           # Snapshot chuỗi đo bình thường từ A101 thật
│   └── synthetic_normal/      # Dữ liệu bình thường mở rộng bằng mô phỏng vật lý
├── validation/
│   ├── real_reviewed/         # Sự cố thật đã được quản lý xác nhận
│   └── synthetic_anomalies/   # Kịch bản sự cố mô phỏng (dùng hiệu chỉnh threshold)
└── test/
    ├── real_holdout/          # Tập dữ liệu thật 15% thời gian cuối giữ lại độc lập
    └── synthetic_scenarios/   # Kịch bản sự cố mô phỏng phục vụ kiểm thử đồ án
```

> [!IMPORTANT]
> **Quy tắc bất biến:**
> - Thư mục `train/` **CHỈ chứa dữ liệu bình thường** (`real_normal` + `synthetic_normal`). Tuyệt đối không chứa bất kỳ file sự cố nào.
> - Dữ liệu sự cố mô phỏng (`synthetic_anomalies`) **chỉ được phép nằm trong `validation/` và `test/`** để cân chỉnh threshold và tính toán metric.

### 10.4. Chia tập dữ liệu

Chia theo trục thời gian (Time-series Split), tuyệt đối không dùng Random K-Fold:

```text
Train:      70% thời gian đầu (dữ liệu bình thường)
Validation: 15% thời gian tiếp theo (dữ liệu bình thường + sự cố để calibrate ngưỡng)
Test:       15% thời gian cuối (đánh giá độc lập)
```

Scaler và baseline chỉ fit trên tập `train/`. Không fit scaler trên toàn dataset để tránh data leakage.


## 11. Quy trình train trên Google Colab

Notebook đề xuất:

```text
notebooks/iot/01_data_audit.ipynb
notebooks/iot/02_feature_engineering.ipynb
notebooks/iot/03_train_isolation_forest.ipynb
notebooks/iot/04_threshold_calibration.ipynb
notebooks/iot/05_evaluation_report.ipynb
```

Các bước:

1. Mount Drive hoặc tải snapshot từ object storage.
2. Đọc manifest, kiểm tra checksum và schema version.
3. Phân tích missing, distribution và drift theo thời gian.
4. Tạo feature bằng một package dùng chung, không viết logic chỉ tồn tại trong notebook.
5. Chia train/validation/test theo thời gian.
6. Fit `RobustScaler` trên train.
7. Train model điện và model nước riêng.
8. Chuyển anomaly score thô về thang risk `0-1` dựa trên validation quantile.
9. Chọn threshold dựa trên false alert/ngày và recall sự cố đã gán nhãn.
10. Đánh giá trên test chưa từng dùng.
11. Xuất model, scaler, feature schema, threshold và report.
12. Upload artifact về object storage/Drive.

Artifact một model:

```text
models/a101-risk/v1/
  electricity_model.joblib
  electricity_scaler.joblib
  water_model.joblib
  water_scaler.joblib
  feature_schema.json
  thresholds.json
  dataset_manifest.json
  metrics.json
  model_manifest.json
  evaluation_report.html
```

`model_manifest.json` bắt buộc có:

```json
{
  "modelVersion": "a101-risk-v1",
  "algorithm": "IsolationForest",
  "datasetVersion": "a101-2026q4-v1",
  "schemaVersion": 1,
  "featureSchemaVersion": 1,
  "trainedAt": "...",
  "codeCommit": "...",
  "riskThresholds": {
    "monitor": 0.50,
    "warning": 0.70,
    "danger": 0.85
  },
  "artifactChecksum": "sha256:...",
  "production": false
}
```

## 12. Đánh giá model

Không dùng mỗi accuracy vì dữ liệu bình thường chiếm đa số.

Các metric bắt buộc:

| Metric | Ý nghĩa |
|---|---|
| Precision | Bao nhiêu cảnh báo là sự cố thật |
| Recall | Bao nhiêu sự cố thật được phát hiện |
| F1 | Cân bằng precision và recall |
| PR-AUC | Phù hợp dữ liệu mất cân bằng |
| False alerts/day | Số cảnh báo sai mỗi ngày |
| Mean detection delay | Thời gian từ lúc sự cố bắt đầu đến lúc phát hiện |
| Recall DANGER | Không bỏ sót sự cố nghiêm trọng |

Mục tiêu ban đầu hợp lý cho đồ án:

- Rule DANGER recall: 100% trên test case định nghĩa trước.
- ML false alert: không quá 1 cảnh báo/thiết bị/ngày khi chạy shadow.
- Không phát notification trùng trong cùng incident window.
- P95 thời gian từ backend nhận telemetry đến WebSocket notification dưới 5 giây, không tính mạng ESP32.

Không ghi “độ chính xác production” nếu chỉ đánh giá bằng dữ liệu mô phỏng.

## 13. AI service

Thêm module:

```text
app/modules/anomaly/
  api/router.py
  api/schemas.py
  application/predict_risk.py
  domain/entities/risk_result.py
  domain/ports/model_repository.py
  infrastructure/features/feature_builder.py
  infrastructure/models/isolation_forest_model.py
  infrastructure/repositories/object_model_repository.py
```

### 13.1. Phân định nơi tính Feature và Nguyên tắc Stateless

Để tránh lỗi **Training-Serving Skew** (sai lệch giữa cách tính feature lúc train và lúc dự đoán thực tế):
- **IoT Service đóng vai trò Client:** Khi có bản ghi hourly mới, IoT Service truy vấn MongoDB lấy tối đa 168 điểm hourly trước đó (7 ngày) và gửi dạng compact history. Khối lượng này nhỏ, đủ tính rolling 3h/6h/24h/168h và so sánh cùng giờ ngày/tuần trước.
- **AI Service là Stateless:** AI Service **không được tự kết nối trực tiếp vào MongoDB production** để tránh phụ thuộc dữ liệu và phân tách bảo mật.
- **Dùng chung `feature_builder.py`:** File logic tính feature trượt và chu kỳ được đóng gói thành một module/package Python dùng chung 100% giữa Notebook trên Google Colab và API FastAPI.

### 13.2. Contract API

Endpoint:

```http
POST /api/sdms/v1/anomaly/predict
X-Service-Token: <internal token>
Content-Type: application/json
```

**Request Payload:**

```json
{
  "reading": {
    "readingId": "ESP32_IOT_01:2026-09-25T03:00:00Z:1h",
    "deviceId": "ESP32_IOT_01",
    "recordedAt": "2026-09-25T03:00:00Z",
    "electricity": {
      "consumptionKwh": 0.073,
      "peakPowerW": 1850.0,
      "avgPowerW": 876.0,
      "minVoltageV": 215.2,
      "avgVoltageV": 220.7,
      "maxVoltageV": 225.1,
      "maxCurrentA": 8.4,
      "avgCurrentA": 4.0,
      "frequencyHz": 50.0,
      "powerFactor": 0.94
    },
    "water": {
      "consumptionLiters": 3.4,
      "activeSeconds": 84,
      "activeMinutes": 1.4,
      "avgFlowRateLpm": 2.43,
      "peakFlowRateLpm": 5.20
    }
  },
  "history": [
    {
      "recordedAt": "2026-09-25T02:55:00Z",
      "electricity": { "consumptionKwh": 0.052, "peakPowerW": 1100.0, "avgPowerW": 620.0, "minVoltageV": 218.0, "maxCurrentA": 5.1 },
      "water": { "consumptionLiters": 0.0, "activeSeconds": 0, "activeMinutes": 0.0, "avgFlowRateLpm": 0.0, "peakFlowRateLpm": 0.0 }
    }
  ],
  "masterContext": {
    "roomCode": "A101",
    "occupantsCount": 4
  }
}
```

**Response chuẩn:**

```json
{
  "readingId": "ESP32_IOT_01:2026-09-25T03:00:00Z:1h",
  "modelVersion": "a101-risk-v1",
  "status": "LEAK_SUSPECTED",
  "severity": "DANGER",
  "riskScore": 0.92,
  "ruleRisk": 0.90,
  "mlElectricRisk": 0.12,
  "mlWaterRisk": 0.92,
  "reasons": [
    "Nước chảy liên tục trong khung giờ ban đêm",
    "Lưu lượng cao hơn nền cùng khung giờ"
  ],
  "processedAt": "2026-09-25T03:00:02.150Z"
}
```

AI service phải fail-safe:

- AI timeout không làm mất telemetry.
- Rule engine vẫn hoạt động nếu AI service chết.
- Prediction timeout mục tiêu 1-2 giây.
- Model load một lần khi service khởi động, không load lại mỗi request.
- Nếu feature schema không khớp, trả lỗi rõ ràng và không tự đoán.


## 14. Incident và vòng đời xử lý (SSOT tại PostgreSQL Backend)

Toàn bộ thực thể `Incident` được lưu trữ và quản lý tại **PostgreSQL của Backend chính (bảng `iot_incidents`)**. IoT Service chỉ gửi yêu cầu tạo/cập nhật thông qua Outbox.

### 14.1. Schema incident (Bảng `iot_incidents` trong PostgreSQL)

```json
{
  "incidentId": "uuid",
  "eventId": "ESP32_IOT_01:A101:LEAK_SUSPECTED:2026092503",
  "deviceId": "ESP32_IOT_01",
  "roomCode": "A101",
  "dataSource": "REAL",
  "type": "LEAK_SUSPECTED",
  "severity": "DANGER",
  "riskScore": 0.92,
  "status": "OPEN",
  "firstDetectedAt": "...",
  "lastDetectedAt": "...",
  "occurrenceCount": 1,
  "readingIds": ["..."],
  "reasons": [
    "Nước chảy liên tục trong khung giờ ban đêm",
    "Lưu lượng cao hơn nền cùng khung giờ"
  ],
  "modelVersion": "a101-risk-v1",
  "notificationStatus": "SENT",
  "acknowledgedBy": "staff-user-uuid",
  "acknowledgedAt": "2026-09-25T03:15:00Z",
  "resolvedBy": "staff-user-uuid",
  "resolvedAt": "2026-09-25T03:45:00Z",
  "resolutionNote": "Đã kiểm tra, thay gioăng cao su van nước lavabo"
}
```

Unique index trên `eventId` để chống duplicate khi retry.

### 14.2. Deduplication và Cooldown

- Cùng loại sự cố, cùng phòng, trong cùng time bucket (ví dụ 1 giờ) dùng chung `eventId`.
- Không tạo notification mới nếu sự cố vẫn đang `OPEN` và mức độ nghiêm trọng không tăng.
- Gửi notification nâng cấp nếu severity leo thang: `WARNING -> DANGER`.
- Được phép nhắc lại (re-alert) sự cố `DANGER` sau mỗi 15-30 phút nếu chưa có nhân sự bấm Acknowledge.
- Sự cố thuộc luồng `SIMULATED` chỉ gửi cho tài khoản test/quản lý demo, tuyệt đối không gửi cho sinh viên thật.

### 14.3. Phân loại cơ chế Đóng sự cố (Resolution Policy)

Tuyệt đối không tự động đóng tất cả các loại sự cố chỉ vì số đo trở về bình thường. Phân loại nghiêm ngặt:

1. **Auto-resolvable (Sự cố nhất thời, tự động đóng):**
   - Áp dụng cho: `OVERLOAD` (ngắn hạn), `VOLTAGE_DROP`, `VOLTAGE_SPIKE`, `DEVICE_OFFLINE`.
   - Điều kiện: nhận `RECOVERY` từ ESP32 sau khi chỉ số ổn định liên tục theo ngưỡng cấu hình, hoặc nhận bản hourly kế tiếp bình thường. Backend chuyển sang `RESOLVED` với ghi chú hệ thống và vẫn lưu dấu vết recovery.
2. **Manual-only Resolvable (Sự cố hư hỏng vật lý / rò rỉ, bắt buộc người đóng):**
   - Áp dụng cho: `LEAK_SUSPECTED`, `SENSOR_ERROR`, `ELECTRICITY_ABNORMAL_HIGH` kéo dài.
   - Lý do: Sinh viên có thể chỉ tạm khóa van nước tổng hoặc rút phích cắm tạm thời trong khi rò rỉ ngầm hoặc lỗi cảm biến vẫn còn.
   - Điều kiện: **Bắt buộc Quản lý hoặc Nhân viên kỹ thuật kiểm tra hiện trường, nhập `resolutionNote` và bấm nút "Xác nhận đã khắc phục" (Resolve)** trên Web UI.


## 15. Tích hợp notification backend

Thêm endpoint nội bộ ở backend:

```http
POST /api/sdms/v1/internal/iot/incidents
X-Service-Token: <internal token>
```

Backend thực hiện:

1. Xác thực service token.
2. Kiểm tra `eventId` để idempotent: nếu đã có bản ghi `OPEN` cùng `eventId`, chỉ cập nhật `lastDetectedAt`, `occurrenceCount`, `readingIds`.
3. Lưu / cập nhật thực thể vào bảng **`iot_incidents` (PostgreSQL SSOT)**.
4. Tìm phòng bằng `roomCode`.
5. Lấy danh sách sinh viên đang ở phòng và nhân viên có role `ADMIN` hoặc `EMPLOYEE`.
6. Loại trùng recipient.
7. Gọi `NotifyService.createSystemNotify(...)` lưu thông báo vào MongoDB backend (thông báo chứa `targetPath: "/management/iot-incidents/" + incidentId`).
8. WebSocket STOMP tự đẩy notification cá nhân tới `/queue/notifies` và broadcast sự cố phòng tới `/topic/iot/incidents` cho dashboard quản lý.
9. Trả kết quả `incidentId`, `status`, `deliveryResult` về cho IoT service để outbox chuyển sang `SENT`.

### 15.1. Phân biệt Acknowledge Notification và Acknowledge Incident

> [!WARNING]
> **Quy tắc phân quyền:**
> - Sinh viên nhận được thông báo trên Web/App và bấm "Đã đọc" chỉ cập nhật trạng thái của thông báo cá nhân (`notifies.isRead = true`). **Hành động này KHÔNG làm thay đổi trạng thái của Sự cố (Incident).**
> - Chỉ người dùng có vai trò **`ADMIN`** hoặc **`EMPLOYEE` (Kỹ thuật viên / Quản lý KTX)** mới có quyền tiếp nhận và giải quyết sự cố thông qua các API nghiệp vụ riêng.

### 15.2. Các API nghiệp vụ quản lý sự cố (Backend chính)

```http
POST /api/sdms/v1/management/iot-incidents/{incidentId}/acknowledge
Authorization: Bearer <staff_jwt_token>
```
*Tác vụ:* Chuyển trạng thái sự cố sang `ACKNOWLEDGED`, ghi nhận `acknowledgedBy = currentUser.id` và `acknowledgedAt = now()`. Broadcast WebSocket cập nhật cho các quản lý khác.

```http
POST /api/sdms/v1/management/iot-incidents/{incidentId}/resolve
Authorization: Bearer <staff_jwt_token>
Content-Type: application/json

{
  "resolutionNote": "Đã kiểm tra hiện trường, thay phao van bồn cầu bị kẹt nước"
}
```
*Tác vụ:* Bắt buộc nhập `resolutionNote`. Chuyển trạng thái sự cố sang `RESOLVED`, ghi nhận `resolvedBy = currentUser.id` và `resolvedAt = now()`.

Mapping thông báo:

| Risk | NotifyKind | Priority | Người nhận | Hành động cần thiết |
|---:|---|---|---|---|
| `< 0.50` | Không gửi | - | - | - |
| `0.50-0.69` | INFO | NORMAL | Quản lý nếu lặp nhiều lần | Theo dõi thêm |
| `0.70-0.84` | WARNING | IMPORTANT | Sinh viên phòng + quản lý | Sinh viên tự kiểm tra, nhân viên theo dõi |
| `>= 0.85` | DANGER | URGENT | Sinh viên phòng + quản lý | Nhân viên bắt buộc đến hiện trường và Acknowledge |

Ví dụ sinh viên:

```text
Cảnh báo nguy cơ rò nước tại phòng A101. Hệ thống ghi nhận nước chảy liên tục
trong khung giờ bất thường. Vui lòng kiểm tra và khóa van nếu có thể thực hiện an toàn.
```

Ví dụ quản lý:

```text
Sự cố IoT mức DANGER tại A101: nghi rò nước, risk 92%.
Vui lòng kiểm tra hiện trường và xác nhận xử lý.
```

## 16. Outbox và tính Atomic tại IoT Service

IoT Service tuân thủ nguyên tắc **Detector-only**: chỉ lưu vết phát hiện thô và sự kiện cần đẩy qua Outbox, tuyệt đối không tự quản lý vòng đời `OPEN / ACKNOWLEDGED / RESOLVED`.

### 16.1. Đảm bảo tính Atomic trên MongoDB (Single-Document Atomicity)

Trong môi trường đồ án hoặc triển khai MongoDB Standalone (không bật Replica Set multi-document transaction), việc ghi telemetry, detection log và outbox riêng rẽ có thể dẫn đến rủi ro: lưu số liệu thành công nhưng crash trước khi lưu outbox, làm mất cảnh báo.

**Giải pháp Single-Document:**
Gộp thông tin phát hiện (`detection`) và trạng thái phân phối (`delivery`) vào **cùng một document duy nhất** trong collection `iot_alert_deliveries` với `_id = eventId`:

```json
{
  "_id": "ESP32_IOT_01:A101:LEAK_SUSPECTED:2026092503",
  "detection": {
    "deviceId": "ESP32_IOT_01",
    "roomCode": "A101",
    "type": "LEAK_SUSPECTED",
    "severity": "DANGER",
    "riskScore": 0.92,
    "ruleRisk": 0.90,
    "mlWaterRisk": 0.92,
    "reasons": [
      "Nước chảy liên tục trong khung giờ ban đêm",
      "Lưu lượng cao hơn nền cùng khung giờ"
    ],
    "detectedAt": "2026-09-25T03:00:02Z",
    "readingIds": ["ESP32_IOT_01:2026-09-25T03:00:00Z:1h"]
  },
  "delivery": {
    "status": "PENDING",
    "attempts": 0,
    "nextRetryAt": "2026-09-25T03:00:02Z",
    "lastError": null,
    "sentAt": null
  }
}
```

Nhờ cơ chế Single-Document Atomic của MongoDB, thao tác ghi sự kiện cảnh báo và trạng thái outbox luôn thành công 100% hoặc thất bại cùng nhau, không bao giờ bị rơi vào trạng thái dở dang.

### 16.2. Luồng xử lý Outbox Worker

```text
IoT Service:
  1. Lưu telemetry vào MongoDB (`iot_hourly_telemetry`) với `riskProcessing.status = PENDING`
  2. Risk worker quét `PENDING`, chạy Rule/AI; nếu service crash thì bản ghi vẫn được xử lý lại
  3. Nếu phát hiện rủi ro (Rule hoặc ML >= 0.70):
     Lưu/Upsert atomic document vào `iot_alert_deliveries` (status = PENDING)
     rồi cập nhật telemetry thành `riskProcessing.status = PROCESSED`
  4. Outbox Scheduled Worker quét các bản ghi `delivery.status: PENDING`:
     Gọi HTTP POST /api/sdms/v1/internal/iot/incidents sang Backend chính
         |
         v
Backend chính:
  Nhận payload -> kiểm tra eventId -> tạo/cập nhật bảng iot_incidents (PostgreSQL SSOT)
    -> tạo notification (MongoDB notifies)
    -> broadcast WebSocket STOMP
    -> trả về HTTP 200 OK kèm incidentId
         |
         v
IoT Service:
  Nhận 200 OK -> cập nhật `delivery.status = SENT`, `sentAt = now()`
  Nếu lỗi kết nối -> cập nhật `delivery.status = RETRY`, tăng `attempts`, tính `nextRetryAt` theo exponential backoff
  Quá số lần retry tối đa (ví dụ 5 lần) -> cập nhật `DEAD_LETTER` và ghi log cảnh báo mức ERROR
```

Trạng thái outbox:

```text
PENDING, PROCESSING, SENT, RETRY, DEAD_LETTER
```

`eventId` đảm bảo backend nhận trùng gói tin khi retry vẫn an toàn (Idempotent), không sinh thông báo rác cho người dùng.


## 17. Quy trình triển khai model

### 17.1. Shadow mode

Model mới phải chạy shadow ít nhất 2-4 tuần:

- Tính và lưu score.
- Không tự gửi notification từ ML.
- Rule Engine vẫn gửi cảnh báo.
- Quản lý review các prediction.
- Tính false alert/day và threshold.

### 17.2. Canary

- Chỉ bật model cho A101.
- Chỉ cho phép model phát `WARNING` trước.
- `DANGER` vẫn cần rule hoặc hai cửa sổ liên tiếp, trừ khi rule an toàn kích hoạt.
- Theo dõi ít nhất 1-2 tuần trước khi nâng cấp.

### 17.3. Quy trình Deploy Model từ Google Drive về AI Service Production

> [!CAUTION]
> **Tuyệt đối không mount Google Drive trực tiếp làm ổ đĩa runtime của AI Service Production** (do giải pháp FUSE mount của Drive dễ bị treo, latency cao và ngắt kết nối đột ngột khi đọc file).

Quy trình chuẩn kỹ thuật:

1. **Huấn luyện trên Colab:** Script train xuất các artifact: `electricity_model.joblib`, `water_model.joblib`, `feature_schema.json`, `thresholds.json`.
2. **Xuất Manifest & Checksum:** Tính mã băm `sha256` cho từng file và ghi vào `model_manifest.json`, sau đó tải toàn bộ thư mục model lên Google Drive của đồ án (`models/a101-risk/{version}/`).
3. **Phê duyệt Version:** Người phụ trách duyệt kết quả trên file `evaluation_report.html`, cập nhật cờ `approved: true` trong manifest.
4. **Tải artifact về Local / Docker Image:** Khi deploy, script CI/CD hoặc lệnh build tải thư mục model được duyệt từ Google Drive về thư mục lưu trữ cục bộ của máy chủ (`/opt/sdms-ai/models/{version}`) hoặc đóng gói trực tiếp vào Docker image của AI Service.
5. **Khởi động và Kiểm tra Tính toàn vẹn (Integrity Check):** 
   - Khi container FastAPI khởi động, service đọc `model_manifest.json`, tính lại `sha256` của các file `.joblib` cục bộ.
   - Nếu checksum khớp 100% $\rightarrow$ load model và scaler vào bộ nhớ RAM.
   - Nếu checksum không khớp hoặc file bị hỏng $\rightarrow$ từ chối khởi động phiên bản mới, ghi log cảnh báo nghiêm trọng.
6. **Cơ chế Rollback an toàn:**
   - Phiên bản model cũ luôn được giữ lại trong thư mục lưu trữ cục bộ với trạng thái `ARCHIVED`.
   - Nếu phiên bản mới gặp sự cố trong quá trình chạy, chuyển biến môi trường `ACTIVE_MODEL_VERSION` về version cũ và khởi động lại service mà không cần huấn luyện lại.


## 18. Retraining và drift

Lịch ban đầu:

- Export dataset: hàng tháng.
- Data quality report: hàng tuần.
- Drift report: hàng tháng.
- Retrain: mỗi 1-3 tháng hoặc khi drift vượt ngưỡng.
- Retrain khẩn cấp nếu thay cảm biến, firmware hoặc vị trí lắp đặt.

Theo dõi drift của:

- `consumptionKwh`
- `peakPowerW`
- `avgVoltageV`
- `consumptionLiters`
- `activeMinutes`
- `avgFlowRateLpm`
- Tỷ lệ cảnh báo theo ngày
- Tỷ lệ cảnh báo bị quản lý reject

Firmware version phải là một phần metadata vì thay thuật toán tính tổng có thể làm distribution đổi mà không phải sự cố.

## 19. Bảo mật

- Không hard-code Wi-Fi password hoặc device key trong repo.
- Đổi các secret đã từng commit.
- Không dùng TLS `setInsecure()` ở firmware production.
- ESP32 chỉ gọi backend public qua HTTPS.
- IoT service và AI service chỉ nằm trong private/internal network.
- Service-to-service dùng token riêng, không tái sử dụng device key.
- Notebook không chứa connection string production.
- Dataset train phải bỏ IP, username và thông tin cá nhân không cần thiết.
- Log không ghi secret hoặc payload chứa credential.
- Model artifact phải có checksum.

## 20. Cấu trúc thư mục cần bổ sung

```text
smart-dormitory-management-system-iot/
  docs/IOT_AI_RISK_MODEL_PLAN.md
  src/main/java/.../telemetry/
  src/main/java/.../risk/
  src/main/java/.../incident/
  src/main/java/.../outbox/

smart-dormitory-management-system-ai/
  app/modules/anomaly/
  scripts/iot/export_telemetry.py
  scripts/iot/train.py
  scripts/iot/evaluate.py
  notebooks/iot/
  tests/unit/modules/anomaly/
  tests/integration/api/test_anomaly.py

smart-dormitory-management-system-server/
  controller/InternalIotIncidentController.java     # Endpoint nội bộ nhận event từ IoT Service
  controller/IotIncidentManagementController.java   # API nghiệp vụ cho Quản lý/Nhân viên (acknowledge, resolve)
  entity/IotIncidentEntity.java                     # Entity bảng iot_incidents (PostgreSQL SSOT)
  repository/IotIncidentRepository.java             # Spring Data JPA Repository
  service/IotIncidentService.java                   # Xử lý vòng đời sự cố, phân công xử lý
  service/IotIncidentNotificationService.java       # Gửi System Notify + WebSocket STOMP
  dto/iot/incident/
  tests/.../IotIncidentNotificationTests.java
```

## 21. Lộ trình triển khai 10 tuần

### Tuần 1: Chuẩn hóa dữ liệu

- Thêm `dataSource` cho thiết bị thật/mô phỏng.
- Thêm `schemaVersion`, `readingId`, `sequenceNumber`, `receivedAt`.
- Thêm quality fields.
- Tạo index unique và index theo device/time.
- Viết data contract JSON.

**Đầu ra:** payload version 1 và test validation.

### Tuần 2: Hourly telemetry, heartbeat và emergency event

- Sửa firmware đo liên tục nhưng chỉ tạo một aggregate hourly.
- Thêm heartbeat 15 phút chỉ cập nhật `lastSeenAt`, không append telemetry.
- Thêm emergency/recovery event gửi ngay và hàng đợi offline.
- Thêm ring-buffer lưu tối đa 24 hourly report chưa gửi.
- Cập nhật trạng thái A101 từ telemetry thật, không từ nút ping giả.

**Đầu ra:** A101 online/offline phản ánh gói tin thật.

### Tuần 3: Incident và Rule Engine

- Tách Rule Engine khỏi `TelemetryService` tại IoT Service; đưa các ngưỡng (2200W, 190V...) vào cấu hình `application.yml`.
- Xây dựng bảng `iot_incidents` trong PostgreSQL Backend chính (SSOT) và entity/repository tương ứng.
- Viết API nghiệp vụ `POST /management/iot-incidents/{id}/acknowledge` và `POST .../resolve` (kèm resolution note) cho Quản lý/Kỹ thuật viên.
- Cấu hình Auto-resolve bằng recovery event/hourly normal kế tiếp và Manual-resolve cho rò rỉ nước, lỗi cảm biến.
- Test overload, voltage drop, leak, offline.

**Đầu ra:** Bảng sự cố có lifecycle hoàn chỉnh trên PostgreSQL và API quản lý chuyên biệt.

### Tuần 4: Notification end-to-end

- Tạo endpoint nội bộ backend `/internal/iot/incidents`.
- Thẩm định `deviceId` với master data phòng và lấy `occupantsCount` thật từ PostgreSQL (Zero-Trust).
- Resolve sinh viên theo phòng và nhân viên có role `ADMIN`/`EMPLOYEE`.
- Gọi `NotifyService.createSystemNotify` kèm `targetPath` trỏ đến sự cố.
- Thêm cơ chế Outbox tại IoT Service và Worker retry đẩy sang Backend.
- Kiểm thử WebSocket: sinh viên đọc notify không làm thay đổi trạng thái incident; chỉ nhân viên bấm API mới chuyển `ACKNOWLEDGED`.

**Đầu ra:** Sự cố A101 phát đúng thông báo, retry không trùng, phân quyền xử lý chặt chẽ.


### Tuần 5: Export dataset và Bootstrap dữ liệu

- Thu thập 2-3 tuần dữ liệu baseline thật từ phòng A101 (chắt lọc vào `datasets/train/real_normal/`).
- Xây generator theo state machine thiết bị điện, sự kiện sử dụng nước, lịch sinh hoạt và nhiễu cảm biến; tổng hợp đầu ra hourly.
- Sinh 6-12 tháng dữ liệu bình thường (`datasets/train/synthetic_normal/`) và các kịch bản sự cố vật lý (`datasets/validation/synthetic_anomalies/`, `datasets/test/synthetic_scenarios/`).
- Viết script export Parquet theo cấu trúc phân vùng vật lý chuẩn.
- Sinh dataset manifest và checksum.
- Tạo data quality report.
- Upload Google Drive/object storage.

> [!IMPORTANT]
> **Quy tắc:** Dữ liệu thật bình thường và synthetic normal dùng bootstrap train; synthetic anomaly **CHỈ dùng cho validation/test**.

**Đầu ra:** Cấu trúc dataset version đầu tiên (`a101-bootstrap-v1`) chuẩn hóa vật lý, sẵn sàng huấn luyện.



### Tuần 6: Feature engineering

- Xây package feature dùng chung.
- Tạo rolling/seasonal feature không leakage.
- Viết notebook audit và feature report.

**Đầu ra:** feature schema version 1.

### Tuần 7: Train model

- Train baseline và Isolation Forest.
- Tách model điện/nước.
- Calibrate risk score.
- Xuất artifact và manifest.

**Đầu ra:** `a101-risk-v1`.

### Tuần 8: AI API và shadow mode

- Thêm anomaly module FastAPI.
- Load model một lần.
- Tích hợp IoT service gọi prediction.
- Lưu score nhưng chưa alert từ ML.

**Đầu ra:** prediction end-to-end và monitoring.

### Tuần 9: Evaluation và feedback

- Thêm UI quản lý xác nhận cảnh báo đúng/sai.
- Tính precision, recall, false alert/day và delay.
- Điều chỉnh threshold.

**Đầu ra:** evaluation report dùng cho khóa luận.

### Tuần 10: Canary và hoàn thiện đồ án

- Bật ML warning cho A101.
- Kiểm thử failure/rollback.
- Hoàn thiện biểu đồ kiến trúc và kết quả thực nghiệm.
- Chốt demo scenario.

**Đầu ra:** bản demo và tài liệu nghiệm thu.

## 22. Kịch bản demo khóa luận

1. A101 gửi telemetry bình thường, dashboard cập nhật và không phát cảnh báo.
2. Simulator tạo quá tải điện ở một phòng mô phỏng; chỉ tài khoản quản lý/demo nhận cảnh báo.
3. A101 hoặc replay dataset tạo rò nước ban đêm.
4. Rule Engine phát hiện ngay.
5. AI trả risk score và lý do.
6. Backend tạo incident và notify.
7. Sinh viên A101 nhận WebSocket notification.
8. Quản lý nhận notification và acknowledge.
9. ESP32 gửi recovery event hoặc hourly report kế tiếp bình thường; incident đủ điều kiện chuyển `RESOLVED`.
10. Dashboard hiển thị lịch sử, model version và thời gian xử lý.

## 23. Test bắt buộc

### Unit test

- Feature calculation.
- Rule threshold boundary.
- Risk combination.
- Event ID generation.
- Incident state transition.
- Recipient resolution.
- Model schema validation.

### Integration test

- Telemetry -> MongoDB.
- Telemetry -> AI prediction.
- AI timeout -> rule vẫn hoạt động.
- Incident -> outbox -> backend notification.
- Retry -> không tạo notification trùng.
- Dữ liệu simulation -> không gửi sinh viên thật.

### Failure test

- MongoDB tạm mất kết nối.
- AI service không hoạt động.
- Backend notification không hoạt động.
- ESP32 gửi trùng sequence.
- Gói đến sai thứ tự.
- Thiết bị reset bộ đếm điện/nước.
- NTP chưa đồng bộ.
- Model artifact hỏng checksum.

## 24. Definition of Done

**Nguyên tắc hiển thị:** UI IoT/AI/điện nước không tự sinh hoặc dùng mock số đo, cảnh báo, biểu đồ hay tỷ lệ biến động. Chỉ hiển thị dữ liệu API có thật (bao gồm bản ghi `SIMULATED` do IoT service tạo và gắn nhãn rõ ràng). Khi API trả rỗng, hiển thị “Không có dữ liệu”; khi service lỗi, hiển thị trạng thái lỗi, không trả số mẫu với HTTP 200. Trang chưa có API phải ở trạng thái rỗng, không dựng dữ liệu minh họa.

Giải pháp được xem là hoàn thành khi:

- [ ] Dữ liệu `REAL` và `SIMULATED` được tách biệt hoàn toàn từ database đến báo cáo đánh giá.
- [ ] A101 chỉ lưu một telemetry tổng hợp mỗi giờ; heartbeat chỉ cập nhật `lastSeenAt`, không làm phình collection.
- [ ] Emergency/recovery event được gửi ngay, độc lập chu kỳ hourly.
- [ ] ESP32 có local ring-buffer tối đa 24 hourly report chống mất dữ liệu khi rớt mạng Wi-Fi.
- [ ] Server áp dụng Zero-Trust: xác thực `deviceId` qua bảng thiết bị, lấy `occupantsCount` thật từ PostgreSQL.
- [ ] Bảng `iot_incidents` trong PostgreSQL là **Single Source of Truth (SSOT)** duy nhất quản lý vòng đời sự cố.
- [ ] IoT Service tuân thủ mô hình Detector-only: chỉ ghi log phát hiện và gửi event qua Transactional Outbox.
- [ ] Có 2 API nghiệp vụ riêng biệt cho Quản lý/Nhân viên: `acknowledge` và `resolve` (bắt buộc kèm `resolutionNote`).
- [ ] Sinh viên đọc thông báo không làm tự động thay đổi trạng thái sự cố.
- [ ] Cơ chế Resolve phân biệt rõ: recovery/hourly normal cho sự cố nhất thời và bắt buộc người đóng cho rò nước/lỗi cảm biến.
- [ ] Hourly telemetry, incident, synthetic scenario và training dataset có schema/version rõ ràng.
- [ ] Rule Engine hoạt động độc lập, không bị tê liệt khi AI Service gặp sự cố (timeout / sập).
- [ ] Toàn bộ ngưỡng an toàn (2200W, 190V...) được tham số hóa trong `application.yml` theo phần cứng thật.
- [ ] Isolation Forest chỉ train bằng inliers: `real_normal` và `synthetic_normal`; `synthetic_anomalies` chỉ dùng Validation/Test.
- [ ] Generator giữ tương quan vật lý điện/nước, có simulation seed, profile version và scenario metadata.
- [ ] Model v1 được định danh là PoC bootstrap từ 2–3 tuần hourly data thật và synthetic normal; không tuyên bố production accuracy.
- [ ] Có báo cáo đánh giá precision/recall/false alert/day tách riêng 2 bảng: dữ liệu `REAL` và dữ liệu `SIMULATED`.
- [ ] Model chạy shadow mode trước khi kích hoạt cảnh báo ML.
- [ ] Có cơ chế rollback model và kiểm tra checksum artifact.
- [ ] Secret firmware đã được thay và TLS được xác minh.


## 25. Ưu tiên thực hiện ngay

Thứ tự triển khai ngắn gọn:

1. Thêm `dataSource=REAL|SIMULATED`.
2. Sửa trạng thái A101 dựa trên telemetry thật.
3. Tạo incident + notification bằng Rule Engine trước.
4. Giữ telemetry hourly, thêm heartbeat không lưu lịch sử, emergency/recovery event và offline ring-buffer.
5. Thu thập 2-3 tuần hourly data thật A101; sinh 6-12 tháng physics-informed synthetic data. `real_normal + synthetic_normal` dùng bootstrap train, `synthetic_anomalies` chỉ dùng validation/test.
6. Export Parquet và train Isolation Forest trên Colab.
7. Chạy shadow mode, thu feedback thật.
8. Chỉ bật cảnh báo ML sau khi đạt tiêu chí false alert.

Đây là hướng phù hợp nhất với trạng thái hiện tại của đồ án: có kết quả cảnh báo sử dụng được ngay nhờ rule, có thành phần AI đủ rõ để nghiên cứu và đánh giá, giải quyết được bài toán thời gian hạn hẹp của Khóa luận tốt nghiệp, đồng thời không tuyên bố sai rằng dữ liệu mô phỏng là độ chính xác trên môi trường thật.
