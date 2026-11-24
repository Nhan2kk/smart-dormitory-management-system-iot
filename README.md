<div align="center">

<img src=".github/assets/sdms-logo.png" alt="SDMS logo" width="120" />

# Smart Dormitory Management System

### Hệ thống quản lý ký túc xá thông minh — Dịch vụ IoT

Đo điện nước tự động tại từng phòng, phát hiện sớm rủi ro và chốt số liệu chính xác để tính tiền.

<p>
  <img src="https://img.shields.io/badge/Java-21-007396?style=for-the-badge&logo=openjdk&logoColor=white" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring_Boot-4.1-6DB33F?style=for-the-badge&logo=springboot&logoColor=white" alt="Spring Boot 4.1" />
  <img src="https://img.shields.io/badge/ESP32-DevKit-E7352C?style=for-the-badge&logo=espressif&logoColor=white" alt="ESP32 DevKit" />
  <img src="https://img.shields.io/badge/MQTT-Mosquitto-660066?style=for-the-badge&logo=eclipsemosquitto&logoColor=white" alt="MQTT Mosquitto" />
  <img src="https://img.shields.io/badge/MongoDB-Atlas-47A248?style=for-the-badge&logo=mongodb&logoColor=white" alt="MongoDB Atlas" />
</p>

[Giới thiệu](#gioi-thieu) · [Điểm nổi bật](#diem-noi-bat) · [Chức năng](#chuc-nang) · [Kiến trúc](#kien-truc) · [Hệ sinh thái](#he-sinh-thai) · [Công nghệ](#cong-nghe)

</div>

---

<a id="gioi-thieu"></a>

## Giới thiệu

**SDMS – Smart Dormitory Management System** là hệ thống quản lý ký túc xá thông minh, số hóa toàn bộ vòng đời lưu trú của sinh viên: từ **đăng ký, xếp phòng, nhận phòng, đóng tiền, theo dõi điện nước** cho đến **chuyển phòng, trả phòng và hoàn tiền**. Hệ thống kết hợp **thiết bị IoT** đo điện nước tại từng phòng và **trí tuệ nhân tạo** để tự động hóa vận hành, phát hiện sớm sự cố và hỗ trợ sinh viên 24/7.

Repository này là **dịch vụ IoT** của SDMS, gồm hai phần:

- **Thiết bị đo tại phòng** — firmware cho bo mạch ESP32 gắn công tơ điện và cảm biến lưu lượng nước.
- **Dịch vụ xử lý dữ liệu** — tiếp nhận số đo, tổng hợp mức tiêu thụ, đánh giá rủi ro và chốt chỉ số điện nước cho từng phòng.

<a id="diem-noi-bat"></a>

## Điểm nổi bật

<table>
<tr>
<td width="50%" valign="top">

**Đo lường tự động**<br/>
Thay thế việc ghi chỉ số thủ công bằng thiết bị đo tại mỗi phòng.

</td>
<td width="50%" valign="top">

**Không mất dữ liệu**<br/>
Đường truyền dự phòng, lưu tạm khi mất mạng và tự gửi bù.

</td>
</tr>
<tr>
<td width="50%" valign="top">

**Cảnh báo sớm**<br/>
Luật nghiệp vụ kết hợp AI phát hiện rò nước, quá tải, sụt áp.

</td>
<td width="50%" valign="top">

**Chốt số chính xác**<br/>
Chốt chỉ số theo công tơ, kiểm tra thiếu hoặc trùng số liệu trước khi tính tiền.

</td>
</tr>
</table>

<a id="doi-tuong"></a>

## Đối tượng sử dụng

| Vai trò | Công việc chính trên hệ thống |
|---|---|
| **Ban quản lý (BQL)** | Điều hành ký túc xá, mở đợt đăng ký, duyệt hồ sơ, cấu hình giá, theo dõi doanh thu và báo cáo |
| **Nhân viên** | Xử lý yêu cầu sửa chữa, kiểm tra phòng, xác minh sự cố IoT, hỗ trợ sinh viên |
| **Sinh viên** | Đăng ký ở, đóng tiền, theo dõi điện nước, gửi yêu cầu, trò chuyện với nhân viên và trợ lý AI |

<a id="chuc-nang"></a>

## Chức năng chính

### Thiết bị đo tại phòng

| Chức năng | Mô tả |
|---|---|
| **Đo điện** | Điện áp, dòng điện, công suất và số điện (kWh) bằng công tơ PZEM-004T |
| **Đo nước** | Lưu lượng nước bằng cảm biến YF-S201 |
| **Gửi số liệu** | Chốt số liệu theo từng giờ và gửi về máy chủ qua kết nối bảo mật, có xác nhận đã nhận |
| **Đường truyền dự phòng** | Tự chuyển sang kênh dự phòng khi kênh chính gặp lỗi |
| **Hàng đợi ngoại tuyến** | Lưu tạm tối đa 24 giờ dữ liệu khi mất mạng, gửi bù khi có mạng trở lại |
| **Chịu mất điện** | Ghi nhớ mốc đầu giờ, tiếp tục đo đúng khung giờ sau khi có điện lại |
| **Giám sát thiết bị** | Báo tín hiệu hoạt động định kỳ, cảnh báo khẩn cấp và báo khôi phục; đèn trạng thái |

### Dịch vụ xử lý dữ liệu

| Chức năng | Mô tả |
|---|---|
| **Tổng hợp tiêu thụ** | Kiểm tra số đo; tổng hợp điện nước theo giờ, ngày, tháng; cung cấp dữ liệu cho biểu đồ |
| **Đánh giá rủi ro** | Bộ luật nghiệp vụ phát hiện tình huống nguy hiểm, kết hợp mô hình AI để tính mức rủi ro tổng hợp và phân mức cảnh báo |
| **Sức khỏe thiết bị** | Phát hiện thiết bị mất kết nối hoặc gửi dữ liệu lỗi |
| **Chốt chỉ số** | Chốt theo công tơ của từng phòng làm cơ sở tính tiền; kiểm tra độ phủ dữ liệu trong kỳ |
| **Mô phỏng** | Tự sinh số liệu mỗi giờ cho phòng chưa có thiết bị theo hồ sơ tiêu thụ; tự bù tối đa 48 giờ khi khởi động lại |
| **Gửi sự kiện tin cậy** | Sự kiện gửi sang máy chủ được lưu hàng đợi và tự gửi lại khi lỗi |
| **Cập nhật thời gian thực** | Báo số liệu mới để giao diện của sinh viên và BQL cập nhật ngay |

<a id="kien-truc"></a>

## Kiến trúc tổng thể

Dịch vụ IoT nằm trong hệ sinh thái SDMS như sau *(khối tô đậm là repository này)*:

```mermaid
flowchart LR
    SV([Sinh viên])
    QL([BQL / Nhân viên])
    WEB[Ứng dụng Web]
    MOB[Ứng dụng Di động]
    SRV[Máy chủ nghiệp vụ]
    IOT[Dịch vụ IoT]
    AI[Dịch vụ AI]
    DEV[Thiết bị đo tại phòng]

    QL --> WEB
    SV --> WEB
    SV --> MOB
    WEB --> SRV
    MOB --> SRV
    DEV --> SRV
    SRV <--> IOT
    IOT --> AI
    SRV --> AI

    classDef current fill:#0d1e4c,stroke:#0d1e4c,color:#ffffff,font-weight:bold
    classDef other fill:#eef2fb,stroke:#9aa8c7,color:#0d1e4c
    class WEB,MOB,SRV,IOT,AI,DEV other
    class IOT current
```

<a id="he-sinh-thai"></a>

## Hệ sinh thái SDMS

| Thành phần | Repository | Vai trò |
|---|---|---|
| Ứng dụng Web | [smart-dormitory-management-system](https://github.com/Nhan2kk/smart-dormitory-management-system) | Trang quản trị cho BQL, nhân viên và cổng thông tin sinh viên |
| Máy chủ nghiệp vụ | [smart-dormitory-management-system-server](https://github.com/Nhan2kk/smart-dormitory-management-system-server) | Xử lý nghiệp vụ, phân quyền và dữ liệu trung tâm |
| Ứng dụng Di động | [smart-dormitory-management-system-mobile](https://github.com/Nhan2kk/smart-dormitory-management-system-mobile) | Ứng dụng dành cho sinh viên trên Android, iOS |
| **Dịch vụ IoT** | **smart-dormitory-management-system-iot** *(repository này)* | Thiết bị đo tại phòng, xử lý số liệu và đánh giá rủi ro điện nước |
| Dịch vụ AI | [smart-dormitory-management-system-ai](https://github.com/Nhan2kk/smart-dormitory-management-system-ai) | Trợ lý nội quy, tra cứu theo quyền và phát hiện bất thường |

<a id="cong-nghe"></a>

## Công nghệ sử dụng

| Hạng mục | Công nghệ |
|---|---|
| Ngôn ngữ | Java 21 · C++ (Arduino cho ESP32) |
| Framework | Spring Boot 4.1 |
| Phần cứng | ESP32 DevKit · PZEM-004T v3 · YF-S201 |
| Giao thức | MQTT over TLS · HTTPS |
| Message broker | Eclipse Mosquitto 2.0 |
| Cơ sở dữ liệu | MongoDB Atlas |
| Triển khai | Docker Compose · Google Cloud · GitHub Actions |

---

<div align="center">

<img src=".github/assets/sdms-logo.png" alt="SDMS" width="40" />

**Smart Dormitory Management System**<br/>
<sub>Khóa luận tốt nghiệp · Hệ thống quản lý ký túc xá thông minh · 2026</sub>

</div>
