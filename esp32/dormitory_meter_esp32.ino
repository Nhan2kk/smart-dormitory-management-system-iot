#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <PZEM004Tv30.h>
#include <Preferences.h>
#include <time.h>
#include <math.h>

// ============================================================
// 1. CẤU HÌNH WIFI VÀ BACKEND SERVER
// ============================================================
const char* WIFI_SSID         = "Quang Nhan";
const char* WIFI_PASSWORD     = "Nhan@0399754203";

// URL Server chính (Cổng 8080 - Server Spring Boot nhận, xác thực rồi chuyển tiếp vào IoT Service 8081)
const char* API_URL           = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/hourly";

// Khóa bí mật xác thực thiết bị (Khớp với IOT_DEVICE_KEY trong .env của Server & IoT)
const char* DEVICE_SECRET_KEY = "sdms-iot-secret-device-key-1";

const char* DEVICE_ID         = "ESP32_IOT_01";
const char* ROOM_CODE         = "ROOM_01";
const char* BUILDING_CODE     = "A";
const int   FLOOR_NUMBER      = 1;
const int   OCCUPANTS_COUNT   = 4;

// ============================================================
// 2. CẤU HÌNH PHẦN CỨNG THỰC TẾ
// PZEM TX -> ESP32 GPIO16 (RX2)
// PZEM RX -> ESP32 GPIO17 (TX2)
// YF-S201 signal -> ESP32 GPIO27
// Nối chung GND giữa ESP32, PZEM và cảm biến nước!
// ============================================================
constexpr uint8_t PZEM_RX_PIN     = 16;
constexpr uint8_t PZEM_TX_PIN     = 17;
constexpr uint8_t FLOW_SENSOR_PIN = 27;
constexpr uint8_t STATUS_LED_PIN  = 2;    // Đèn LED báo trạng thái

// Cảm biến lưu lượng YF-S201: 450 xung / lít
constexpr float PULSES_PER_LITER  = 450.0F;

// ============================================================
// 3. CHẾ ĐỘ HOẠT ĐỘNG
// ============================================================
// Đặt TEST_MODE = false => Gửi dữ liệu đúng mỗi 3600 GIÂY (1 GIỜ theo đúng yêu cầu)
// Đặt TEST_MODE = true  => Gửi mỗi 60 GIÂY (nếu cần test nhanh)
#define TEST_MODE             false

#if TEST_MODE
  constexpr unsigned long SEND_INTERVAL_MS = 60000UL;      // 60 giây (Test nhanh)
#else
  constexpr unsigned long SEND_INTERVAL_MS = 3600000UL;    // 3600 giây (1 giờ chuẩn thực tế)
#endif

constexpr unsigned long WATER_MEASURE_INTERVAL_MS    = 1000;
constexpr unsigned long ELECTRIC_MEASURE_INTERVAL_MS = 2000;
constexpr unsigned long SAVE_WATER_TOTAL_INTERVAL_MS = 60000;
constexpr unsigned long WIFI_RETRY_INTERVAL_MS       = 10000;
constexpr unsigned long HTTP_TIMEOUT_MS              = 8000;

// Khởi tạo phần cứng
HardwareSerial pzemSerial(2);
PZEM004Tv30 pzem(pzemSerial, PZEM_RX_PIN, PZEM_TX_PIN);
Preferences preferences;

volatile unsigned long pulseCount = 0;

// Biến tức thời
float voltage = 0.0F;
float current = 0.0F;
float power = 0.0F;
float energyKwh = 0.0F;
float frequency = 0.0F;
float powerFactor = 0.0F;
bool  electricDataValid = false;

float flowRate = 0.0F;
float totalLiters = 0.0F;

// Biến tích lũy cho báo cáo theo chu kỳ (1 giờ hoặc 60s)
double periodStartKwh = 0.0;
double periodStartLiters = 0.0;
double peakPowerW = 0.0;
double sumPowerW = 0.0;
unsigned long electricSampleCount = 0;
double minVoltageV = 999.0;
double sumVoltageV = 0.0;
double maxCurrentA = 0.0;

unsigned long activeSecondsThisPeriod = 0;
double peakFlowRateLpm = 0.0;
double sumFlowRateLpm = 0.0;
unsigned long waterSampleCount = 0;

unsigned long lastWaterMeasureTime = 0;
unsigned long lastElectricMeasureTime = 0;
unsigned long lastSendTime = 0;
unsigned long lastWaterTotalSaveTime = 0;
unsigned long lastWiFiRetryTime = 0;

void IRAM_ATTR pulseCounter() {
  pulseCount++;
}

void connectWiFi() {
  if (WiFi.status() == WL_CONNECTED) {
    return;
  }

  Serial.print("Dang ket noi WiFi: ");
  Serial.println(WIFI_SSID);

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);

  const unsigned long startedAt = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - startedAt < 15000) {
    delay(500);
    Serial.print('.');
    digitalWrite(STATUS_LED_PIN, !digitalRead(STATUS_LED_PIN));
  }

  Serial.println();
  if (WiFi.status() == WL_CONNECTED) {
    digitalWrite(STATUS_LED_PIN, LOW);
    Serial.println("WiFi connected");
    Serial.print("ESP32 IP: ");
    Serial.println(WiFi.localIP());
  } else {
    Serial.println("Chua ket noi duoc WiFi, se thu lai sau.");
  }
}

void measureWater(unsigned long now) {
  const unsigned long elapsedMs = now - lastWaterMeasureTime;
  if (elapsedMs < WATER_MEASURE_INTERVAL_MS) {
    return;
  }
  lastWaterMeasureTime = now;

  noInterrupts();
  const unsigned long pulses = pulseCount;
  pulseCount = 0;
  interrupts();

  const float elapsedSeconds = elapsedMs / 1000.0F;
  const float liters = pulses / PULSES_PER_LITER;

  totalLiters += liters;
  flowRate = elapsedSeconds > 0.0F ? (liters / elapsedSeconds) * 60.0F : 0.0F;

  // Cập nhật thống kê chu kỳ
  if (flowRate > 0.1F) {
    activeSecondsThisPeriod += (elapsedMs / 1000);
  }
  if (flowRate > peakFlowRateLpm) {
    peakFlowRateLpm = flowRate;
  }
  sumFlowRateLpm += flowRate;
  waterSampleCount++;

  Serial.print("Nuoc: ");
  Serial.print(flowRate, 2);
  Serial.print(" L/min | Tong: ");
  Serial.print(totalLiters, 3);
  Serial.println(" L");
}

void measureElectric(unsigned long now) {
  if (now - lastElectricMeasureTime < ELECTRIC_MEASURE_INTERVAL_MS) {
    return;
  }
  lastElectricMeasureTime = now;

  const float measuredVoltage = pzem.voltage();
  if (isnan(measuredVoltage)) {
    electricDataValid = false;
    Serial.println("Khong doc duoc PZEM. Kiem tra RX/TX, nguon va GND.");
    return;
  }

  const float measuredCurrent = pzem.current();
  const float measuredPower = pzem.power();
  const float measuredEnergy = pzem.energy();
  const float measuredFrequency = pzem.frequency();
  const float measuredPowerFactor = pzem.pf();

  electricDataValid = !isnan(measuredCurrent) &&
                      !isnan(measuredPower) &&
                      !isnan(measuredEnergy);

  if (!electricDataValid) {
    Serial.println("PZEM phan hoi nhung du lieu dien chua day du.");
    return;
  }

  voltage = measuredVoltage;
  current = measuredCurrent;
  power = measuredPower;
  energyKwh = measuredEnergy;
  frequency = isnan(measuredFrequency) ? 0.0F : measuredFrequency;
  powerFactor = isnan(measuredPowerFactor) ? 0.0F : measuredPowerFactor;

  // Cập nhật thống kê chu kỳ
  if (power > peakPowerW) peakPowerW = power;
  sumPowerW += power;
  if (voltage < minVoltageV) minVoltageV = voltage;
  sumVoltageV += voltage;
  if (current > maxCurrentA) maxCurrentA = current;
  electricSampleCount++;

  Serial.print("Dien: ");
  Serial.print(voltage, 1);
  Serial.print(" V | ");
  Serial.print(current, 3);
  Serial.print(" A | ");
  Serial.print(power, 1);
  Serial.print(" W | ");
  Serial.print(energyKwh, 3);
  Serial.print(" kWh | ");
  Serial.print(frequency, 1);
  Serial.print(" Hz | PF: ");
  Serial.println(powerFactor, 2);
}

void saveWaterTotal(unsigned long now) {
  if (now - lastWaterTotalSaveTime < SAVE_WATER_TOTAL_INTERVAL_MS) {
    return;
  }
  lastWaterTotalSaveTime = now;
  preferences.putFloat("totalLiters", totalLiters);
}

void sendHourlyReport() {
  if (WiFi.status() != WL_CONNECTED) {
    Serial.println("Bo qua gui du lieu: WiFi chua ket noi.");
    return;
  }

  digitalWrite(STATUS_LED_PIN, HIGH);
  Serial.println("\n==================== GUI BAO CAO THEO GIO ====================");

  // Tính lượng tiêu thụ trong chu kỳ
  double currentKwh = electricDataValid ? energyKwh : periodStartKwh;
  double consumptionKwh = currentKwh - periodStartKwh;
  if (consumptionKwh < 0.0) consumptionKwh = 0.0;

  double currentLiters = totalLiters;
  double consumptionLiters = currentLiters - periodStartLiters;
  if (consumptionLiters < 0.0) consumptionLiters = 0.0;
  double consumptionM3 = consumptionLiters / 1000.0;

  double avgPowerW = (electricSampleCount > 0) ? (sumPowerW / electricSampleCount) : (double)power;
  double avgVoltageV = (electricSampleCount > 0) ? (sumVoltageV / electricSampleCount) : (double)voltage;
  if (minVoltageV > 500.0) minVoltageV = avgVoltageV;

  int activeMinutes = (int)(activeSecondsThisPeriod / 60);
  double avgFlowRateLpm = (waterSampleCount > 0) ? (sumFlowRateLpm / waterSampleCount) : (double)flowRate;

  // Lấy thời gian UTC
  time_t nowTime = time(nullptr);
  char timeBuffer[30];
  strftime(timeBuffer, sizeof(timeBuffer), "%Y-%m-%dT%H:%M:%SZ", gmtime(&nowTime));

  // Đóng gói JSON thuần (không phụ thuộc vào bất kỳ thư viện ArduinoJson nào)
  String json = "{";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"timestamp\":\"" + String(timeBuffer) + "\",";
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"buildingCode\":\"" + String(BUILDING_CODE) + "\",";
  json += "\"floor\":" + String(FLOOR_NUMBER) + ",";
  json += "\"occupantsCount\":" + String(OCCUPANTS_COUNT) + ",";

  // Nhánh Điện
  json += "\"electricity\":{";
  json += "\"startKwh\":" + String(periodStartKwh, 3) + ",";
  json += "\"endKwh\":" + String(currentKwh, 3) + ",";
  json += "\"consumptionKwh\":" + String(consumptionKwh, 3) + ",";
  json += "\"peakPowerW\":" + String(peakPowerW, 1) + ",";
  json += "\"avgPowerW\":" + String(avgPowerW, 1) + ",";
  json += "\"minVoltageV\":" + String(minVoltageV, 1) + ",";
  json += "\"avgVoltageV\":" + String(avgVoltageV, 1) + ",";
  json += "\"maxCurrentA\":" + String(maxCurrentA, 2);
  json += "},";

  // Nhánh Nước
  json += "\"water\":{";
  json += "\"startM3\":" + String(periodStartLiters / 1000.0, 4) + ",";
  json += "\"endM3\":" + String(currentLiters / 1000.0, 4) + ",";
  json += "\"consumptionM3\":" + String(consumptionM3, 4) + ",";
  json += "\"consumptionLiters\":" + String(consumptionLiters, 1) + ",";
  json += "\"activeMinutes\":" + String(activeMinutes) + ",";
  json += "\"avgFlowRateLpm\":" + String(avgFlowRateLpm, 2) + ",";
  json += "\"peakFlowRateLpm\":" + String(peakFlowRateLpm, 2);
  json += "},";

  // Đồng thời giữ các trường phẳng để tương thích ngược 100%
  json += "\"voltage\":" + String(electricDataValid ? voltage : 0.0F, 1) + ",";
  json += "\"current\":" + String(electricDataValid ? current : 0.0F, 2) + ",";
  json += "\"power\":" + String(electricDataValid ? power : 0.0F, 1) + ",";
  json += "\"energyKwh\":" + String(electricDataValid ? energyKwh : 0.0F, 3) + ",";
  json += "\"frequency\":" + String(electricDataValid ? frequency : 0.0F, 1) + ",";
  json += "\"powerFactor\":" + String(electricDataValid ? powerFactor : 0.0F, 2) + ",";
  json += "\"flowRate\":" + String(flowRate, 2) + ",";
  json += "\"totalLiters\":" + String(totalLiters, 2);
  json += "}";

  Serial.println("[PAYLOAD]");
  Serial.println(json);

  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);

  WiFiClient client;
  WiFiClientSecure clientSecure;
  bool isHttps = String(API_URL).startsWith("https://");
  bool beginSuccess = false;

  if (isHttps) {
    clientSecure.setInsecure(); // Tự động chấp nhận SSL certificate (hỗ trợ DuckDNS, Let's Encrypt, Cloudflare)
    beginSuccess = http.begin(clientSecure, API_URL);
  } else {
    beginSuccess = http.begin(client, API_URL);
  }

  if (beginSuccess) {
    http.addHeader("Content-Type", "application/json");
    http.addHeader("X-Device-Key", DEVICE_SECRET_KEY); // Gửi khóa bảo mật cho Server 8080

    const int httpCode = http.POST(json);
    if (httpCode >= 200 && httpCode < 300) {
      Serial.printf("[HTTP %d] Gui thanh cong!\n", httpCode);
      Serial.println(http.getString());

      // Chốt điểm đầu cho chu kỳ kế tiếp
      periodStartKwh = currentKwh;
      periodStartLiters = currentLiters;

      // Reset các biến tích lũy
      peakPowerW = 0.0;
      sumPowerW = 0.0;
      electricSampleCount = 0;
      minVoltageV = 999.0;
      sumVoltageV = 0.0;
      maxCurrentA = 0.0;

      activeSecondsThisPeriod = 0;
      peakFlowRateLpm = 0.0;
      sumFlowRateLpm = 0.0;
      waterSampleCount = 0;
    } else {
      Serial.printf("[HTTP %d] Server tra ve loi: %s\n", httpCode, http.getString().c_str());
      Serial.println("[NOTE] Giu nguyen chi so dau de gui bu o chu ky tiep theo.");
    }
    http.end();
  } else {
    Serial.println("Khong khoi tao duoc HTTP client.");
  }

  digitalWrite(STATUS_LED_PIN, LOW);
  Serial.println("==============================================================");
}

void setup() {
  Serial.begin(115200);
  delay(1000);

  Serial.println("=================================================");
  Serial.println(" SMART DORMITORY SYSTEM - ESP32 SENSOR HUB");
  Serial.println("=================================================");

  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(STATUS_LED_PIN, LOW);

  // Đọc chỉ số nước đã lưu trong bộ nhớ Flash (NVS)
  preferences.begin("iot-meter", false);
  totalLiters = preferences.getFloat("totalLiters", 0.0F);
  Serial.printf("Khoi phuc tong nuoc tu Flash: %.3f L\n", totalLiters);

  // Cấu hình ngắt cảm biến nước
  pinMode(FLOW_SENSOR_PIN, INPUT_PULLUP);
  attachInterrupt(digitalPinToInterrupt(FLOW_SENSOR_PIN), pulseCounter, FALLING);

  // Kết nối WiFi
  connectWiFi();

  // Đồng bộ giờ thực NTP (UTC+7)
  configTime(7 * 3600, 0, "pool.ntp.org", "time.google.com");

  const unsigned long now = millis();
  lastWaterMeasureTime = now;
  lastElectricMeasureTime = now - ELECTRIC_MEASURE_INTERVAL_MS;
  lastSendTime = now;
  lastWaterTotalSaveTime = now;
  lastWiFiRetryTime = now;

  periodStartLiters = totalLiters;
  // Đọc thử PZEM để lấy chỉ số điện ban đầu
  float initEnergy = pzem.energy();
  if (!isnan(initEnergy)) {
    periodStartKwh = initEnergy;
  }

  Serial.printf("Che do: %s | Chu ky gui: %lu giay\n",
                TEST_MODE ? "TEST NHANH (60s)" : "1 GIO CHUAN (3600s)",
                SEND_INTERVAL_MS / 1000);
}

void loop() {
  const unsigned long now = millis();

  // Đo nước mỗi 1 giây
  measureWater(now);

  // Đo điện mỗi 2 giây
  measureElectric(now);

  // Lưu tổng lít nước vào flash định kỳ mỗi 60 giây
  saveWaterTotal(now);

  // Tự động thử kết nối lại WiFi nếu mất
  if (WiFi.status() != WL_CONNECTED && now - lastWiFiRetryTime >= WIFI_RETRY_INTERVAL_MS) {
    lastWiFiRetryTime = now;
    connectWiFi();
  }

  // Hết chu kỳ (1 giờ hoặc 60s test) -> gửi dữ liệu lên Backend
  if (now - lastSendTime >= SEND_INTERVAL_MS) {
    lastSendTime = now;
    sendHourlyReport();
  }
}
