#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <PZEM004Tv30.h>
#include <Preferences.h>
#include <time.h>
#include <math.h>

// Cau hinh truc tiep truoc khi nap ESP32. Khong commit file sau khi dien key that.
#define IOT_WIFI_SSID "Quang Nhan"
#define IOT_WIFI_PASSWORD "Nhan@0399754203"
#define IOT_DEVICE_SECRET ""
#define IOT_TLS_ROOT_CA R"EOF(
-----BEGIN CERTIFICATE-----
-----END CERTIFICATE-----
)EOF"


// ============================================================
// 1. CẤU HÌNH WIFI VÀ BACKEND SERVER
// ============================================================
const char* WIFI_SSID         = IOT_WIFI_SSID;
const char* WIFI_PASSWORD     = IOT_WIFI_PASSWORD;

// URL Server chính Spring Boot
const char* API_HOURLY_URL    = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/hourly";
const char* API_HEARTBEAT_URL = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/heartbeat";
const char* API_EMERGENCY_URL = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/emergency";
const char* API_RECOVERY_URL  = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/recovery";

// Khóa bí mật xác thực thiết bị (Khớp với IOT_DEVICE_KEY trong .env của Server & IoT)
const char* DEVICE_SECRET_KEY = IOT_DEVICE_SECRET;
const char* TLS_ROOT_CA       = IOT_TLS_ROOT_CA;

const char* DEVICE_ID         = "ESP32_IOT_01";
const char* ROOM_CODE         = "A101";
const char* BUILDING_CODE     = "A";
const int   FLOOR_NUMBER      = 1;
const int   OCCUPANTS_COUNT   = 4;
const char* FIRMWARE_VERSION  = "v1.2.0-pzem-flow";
const char* SCHEMA_VERSION    = "1.0.0";

// ============================================================
// 2. CẤU HÌNH PHẦN CỨNG THỰC TẾ
// PZEM TX -> ESP32 GPIO16 (RX2)
// PZEM RX -> ESP32 GPIO17 (TX2)
// YF-S201 signal -> ESP32 GPIO27
// ============================================================
constexpr uint8_t PZEM_RX_PIN     = 16;
constexpr uint8_t PZEM_TX_PIN     = 17;
constexpr uint8_t FLOW_SENSOR_PIN = 27;
constexpr uint8_t STATUS_LED_PIN  = 2;    // Đèn LED báo trạng thái

constexpr float PULSES_PER_LITER  = 450.0F;

// ============================================================
// 3. CHẾ ĐỘ HOẠT ĐỘNG & THỜI GIAN
// ============================================================
constexpr time_t HOUR_SECONDS = 3600;
constexpr time_t CLOCK_VALID_AFTER = 1700000000;

constexpr unsigned long HEARTBEAT_INTERVAL_MS        = 900000UL;  // 15 phút
constexpr unsigned long WATER_MEASURE_INTERVAL_MS    = 1000UL;
constexpr unsigned long ELECTRIC_MEASURE_INTERVAL_MS = 2000UL;
constexpr unsigned long SAVE_WATER_TOTAL_INTERVAL_MS = 60000UL;
constexpr unsigned long WIFI_RETRY_INTERVAL_MS       = 10000UL;
constexpr unsigned long HTTP_TIMEOUT_MS              = 8000UL;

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
bool  periodEnergyBaselineValid = false;

float flowRate = 0.0F;
float totalLiters = 0.0F;

// Thống kê chu kỳ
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

unsigned long sequenceNumber = 1;
bool inEmergencyState = false;
char currentEmergencyType[40] = "";
unsigned long emergencyTriggeredAt = 0;
unsigned long normalMetricSince = 0;

unsigned long lastWaterMeasureTime = 0;
unsigned long lastElectricMeasureTime = 0;
time_t periodStartEpoch = 0;
time_t nextHourEndEpoch = 0;
unsigned long lastHeartbeatTime = 0;
unsigned long lastWaterTotalSaveTime = 0;
unsigned long lastWiFiRetryTime = 0;
unsigned long lastQueueRetryTime = 0;

// ============================================================
// 4. HÀNG ĐỢI OFFLINE RING BUFFER (24 BẢN GHI CHO 24 GIỜ)
// ============================================================
struct OfflineTelemetryRecord {
  char timestamp[30];
  unsigned long seq;
  double startKwh;
  double endKwh;
  double consumptionKwh;
  double peakPowerW;
  double avgPowerW;
  double minVoltageV;
  double avgVoltageV;
  double maxCurrentA;
  double startM3;
  double endM3;
  double consumptionM3;
  double consumptionLiters;
  unsigned long activeSeconds;
  double avgFlowRateLpm;
  double peakFlowRateLpm;
  int sampleCount;
  bool sensorReadOk;
  int rssi;
};

constexpr int OFFLINE_QUEUE_SIZE = 24;
OfflineTelemetryRecord offlineQueue[OFFLINE_QUEUE_SIZE];
// Kept outside the old record layout so queued reports survive a firmware upgrade.
time_t offlineIntervalStarts[OFFLINE_QUEUE_SIZE] = {};
time_t offlineIntervalEnds[OFFLINE_QUEUE_SIZE] = {};
int offlineQueueCount = 0;
int offlineQueueHead = 0;
constexpr int SAFETY_QUEUE_SIZE = 4;

void enqueueSafetyEvent(const char* url, const String& payload) {
  int count = constrain(preferences.getInt("safetyCount", 0), 0, SAFETY_QUEUE_SIZE);
  int head = constrain(preferences.getInt("safetyHead", 0), 0, SAFETY_QUEUE_SIZE - 1);
  int slot = (head + count) % SAFETY_QUEUE_SIZE;
  if (count == SAFETY_QUEUE_SIZE) {
    slot = head;
    head = (head + 1) % SAFETY_QUEUE_SIZE;
  } else {
    count++;
  }
  preferences.putString(("safetyUrl" + String(slot)).c_str(), url);
  preferences.putString(("safetyBody" + String(slot)).c_str(), payload);
  preferences.putInt("safetyCount", count);
  preferences.putInt("safetyHead", head);
}

void persistOfflineQueue() {
  preferences.putBytes("offlineQueue", offlineQueue, sizeof(offlineQueue));
  preferences.putBytes("offlineStart", offlineIntervalStarts, sizeof(offlineIntervalStarts));
  preferences.putBytes("offlineEnd", offlineIntervalEnds, sizeof(offlineIntervalEnds));
  preferences.putInt("offlineCount", offlineQueueCount);
  preferences.putInt("offlineHead", offlineQueueHead);
}

void restoreOfflineQueue() {
  if (preferences.getBytesLength("offlineQueue") == sizeof(offlineQueue)) {
    preferences.getBytes("offlineQueue", offlineQueue, sizeof(offlineQueue));
    offlineQueueCount = constrain(preferences.getInt("offlineCount", 0), 0, OFFLINE_QUEUE_SIZE);
    offlineQueueHead = constrain(preferences.getInt("offlineHead", 0), 0, OFFLINE_QUEUE_SIZE - 1);
    if (preferences.getBytesLength("offlineStart") == sizeof(offlineIntervalStarts)) {
      preferences.getBytes("offlineStart", offlineIntervalStarts, sizeof(offlineIntervalStarts));
    }
    if (preferences.getBytesLength("offlineEnd") == sizeof(offlineIntervalEnds)) {
      preferences.getBytes("offlineEnd", offlineIntervalEnds, sizeof(offlineIntervalEnds));
    }
  }
}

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
    Serial.println("WiFi connected!");
    Serial.print("ESP32 IP: ");
    Serial.println(WiFi.localIP());
  } else {
    Serial.println("Chua ket noi duoc WiFi, se thu lai sau.");
  }
}

void formatUtc(time_t epoch, char* buffer, size_t size) {
  struct tm utcTime;
  gmtime_r(&epoch, &utcTime);
  strftime(buffer, size, "%Y-%m-%dT%H:%M:%SZ", &utcTime);
}

void beginWallClockPeriod(time_t epoch) {
  periodStartEpoch = epoch;
  nextHourEndEpoch = (epoch / HOUR_SECONDS + 1) * HOUR_SECONDS;
  periodStartLiters = totalLiters;
  periodEnergyBaselineValid = false;
  if (electricDataValid) {
    periodStartKwh = energyKwh;
    periodEnergyBaselineValid = true;
  } else {
    float meterEnergy = pzem.energy();
    if (!isnan(meterEnergy)) {
      periodStartKwh = meterEnergy;
      periodEnergyBaselineValid = true;
    }
  }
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
  Serial.printf("[CLOCK] Bat dau khoang do luc %ld, chot luc %ld\n",
                (long)periodStartEpoch, (long)nextHourEndEpoch);
}

bool postJson(const char* url, const String& jsonPayload) {
  if (WiFi.status() != WL_CONNECTED) {
    return false;
  }

  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);

  WiFiClient client;
  WiFiClientSecure clientSecure;
  bool isHttps = String(url).startsWith("https://");
  bool beginSuccess = false;

  if (isHttps) {
    if (time(nullptr) < 1700000000) {
      Serial.println("[TLS] Dang cho dong bo NTP truoc khi xac thuc chung chi.");
      return false;
    }
    if (strlen(TLS_ROOT_CA) == 0) {
      Serial.println("[TLS] Chua cau hinh root CA trong secrets.h; tu choi ket noi khong an toan.");
      return false;
    }
    clientSecure.setCACert(TLS_ROOT_CA);
    beginSuccess = http.begin(clientSecure, url);
  } else {
    beginSuccess = http.begin(client, url);
  }

  if (!beginSuccess) {
    return false;
  }

  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-Device-Key", DEVICE_SECRET_KEY);

  int httpCode = http.POST(jsonPayload);
  bool success = (httpCode >= 200 && httpCode < 300);
  if (success) {
    Serial.printf("[HTTP %d] POST %s thanh cong!\n", httpCode, url);
  } else {
    Serial.printf("[HTTP %d] POST %s that bai: %s\n", httpCode, url, http.getString().c_str());
  }
  http.end();
  return success;
}

void flushSafetyEvents() {
  int count = constrain(preferences.getInt("safetyCount", 0), 0, SAFETY_QUEUE_SIZE);
  int head = constrain(preferences.getInt("safetyHead", 0), 0, SAFETY_QUEUE_SIZE - 1);
  while (count > 0 && WiFi.status() == WL_CONNECTED) {
    String urlKey = "safetyUrl" + String(head);
    String bodyKey = "safetyBody" + String(head);
    String url = preferences.getString(urlKey.c_str(), "");
    String body = preferences.getString(bodyKey.c_str(), "");
    if (url.isEmpty() || body.isEmpty() || !postJson(url.c_str(), body)) {
      break;
    }
    preferences.remove(urlKey.c_str());
    preferences.remove(bodyKey.c_str());
    head = (head + 1) % SAFETY_QUEUE_SIZE;
    count--;
    preferences.putInt("safetyCount", count);
    preferences.putInt("safetyHead", head);
  }
}

void sendHeartbeat() {
  Serial.println("\n[HEARTBEAT] Gui heartbeat 15 phut...");
  String json = "{";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"firmwareVersion\":\"" + String(FIRMWARE_VERSION) + "\",";
  json += "\"rssi\":" + String(WiFi.RSSI()) + ",";
  json += "\"uptimeSeconds\":" + String(millis() / 1000) + ",";
  json += "\"freeHeap\":" + String(ESP.getFreeHeap()) + ",";
  json += "\"sensorReadOk\":" + String(electricDataValid ? "true" : "false");
  json += "}";

  postJson(API_HEARTBEAT_URL, json);
}

void sendEmergencyEvent(const char* type, const char* message) {
  Serial.printf("\n[EMERGENCY] Kich hoat su co khan cap: %s (%s)\n", type, message);
  String json = "{";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"type\":\"" + String(type) + "\",";
  json += "\"severity\":\"DANGER\",";
  json += "\"message\":\"" + String(message) + "\",";
  json += "\"voltage\":" + String(voltage, 1) + ",";
  json += "\"power\":" + String(power, 1) + ",";
  json += "\"flowRate\":" + String(flowRate, 2);
  json += "}";

  inEmergencyState = true;
  strncpy(currentEmergencyType, type, sizeof(currentEmergencyType) - 1);
  currentEmergencyType[sizeof(currentEmergencyType) - 1] = '\0';
  emergencyTriggeredAt = millis();
  normalMetricSince = 0;
  if (!postJson(API_EMERGENCY_URL, json)) {
    enqueueSafetyEvent(API_EMERGENCY_URL, json);
  }
}

void sendRecoveryEvent(const char* reason) {
  Serial.printf("\n[RECOVERY] Gui su kien phuc hoi: %s\n", reason);
  String json = "{";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"type\":\"" + String(currentEmergencyType) + "\",";
  json += "\"reason\":\"" + String(reason) + "\",";
  json += "\"voltage\":" + String(voltage, 1) + ",";
  json += "\"power\":" + String(power, 1) + ",";
  json += "\"flowRate\":" + String(flowRate, 2);
  json += "}";

  inEmergencyState = false;
  if (!postJson(API_RECOVERY_URL, json)) {
    enqueueSafetyEvent(API_RECOVERY_URL, json);
  }
  currentEmergencyType[0] = '\0';
}

void enqueueOfflineRecord(const OfflineTelemetryRecord& rec, time_t intervalStart, time_t intervalEnd) {
  if (offlineQueueCount < OFFLINE_QUEUE_SIZE) {
    int tail = (offlineQueueHead + offlineQueueCount) % OFFLINE_QUEUE_SIZE;
    offlineQueue[tail] = rec;
    offlineIntervalStarts[tail] = intervalStart;
    offlineIntervalEnds[tail] = intervalEnd;
    offlineQueueCount++;
    Serial.printf("[OFFLINE] Da luu ban ghi vao hang doi (%d/%d)\n", offlineQueueCount, OFFLINE_QUEUE_SIZE);
  } else {
    // Ring buffer ghi đè phần tử cũ nhất
    offlineQueue[offlineQueueHead] = rec;
    offlineIntervalStarts[offlineQueueHead] = intervalStart;
    offlineIntervalEnds[offlineQueueHead] = intervalEnd;
    offlineQueueHead = (offlineQueueHead + 1) % OFFLINE_QUEUE_SIZE;
    Serial.println("[OFFLINE] Hang doi day, da ghi de ban ghi cu nhat.");
  }
  persistOfflineQueue();
}

String serializeTelemetryRecord(const OfflineTelemetryRecord& rec, bool isBackfill,
                                time_t intervalStart, time_t intervalEnd) {
  String json = "{";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"timestamp\":\"" + String(rec.timestamp) + "\",";
  if (intervalStart > 0 && intervalEnd > intervalStart) {
    char startBuffer[30];
    formatUtc(intervalStart, startBuffer, sizeof(startBuffer));
    json += "\"intervalStart\":\"" + String(startBuffer) + "\",";
    json += "\"intervalEnd\":\"" + String(rec.timestamp) + "\",";
    const time_t duration = intervalEnd - intervalStart;
    if (duration < HOUR_SECONDS - 50) {
      json += "\"qualityFlags\":[\"PARTIAL_INTERVAL\"],";
    } else if (duration > HOUR_SECONDS + 50) {
      json += "\"qualityFlags\":[\"LONG_INTERVAL\"],";
    }
  }
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"buildingCode\":\"" + String(BUILDING_CODE) + "\",";
  json += "\"floor\":" + String(FLOOR_NUMBER) + ",";
  json += "\"occupantsCount\":" + String(OCCUPANTS_COUNT) + ",";
  json += "\"schemaVersion\":\"" + String(SCHEMA_VERSION) + "\",";
  json += "\"sequenceNumber\":" + String(rec.seq) + ",";
  json += "\"firmwareVersion\":\"" + String(FIRMWARE_VERSION) + "\",";
  json += "\"rssi\":" + String(rec.rssi) + ",";
  json += "\"activeSeconds\":" + String(rec.activeSeconds) + ",";
  json += "\"sampleCount\":" + String(rec.sampleCount) + ",";
  json += "\"sensorReadOk\":" + String(rec.sensorReadOk ? "true" : "false") + ",";
  json += "\"isBackfill\":" + String(isBackfill ? "true" : "false") + ",";

  // Nhánh Điện
  json += "\"electricity\":{";
  json += "\"startKwh\":" + String(rec.startKwh, 3) + ",";
  json += "\"endKwh\":" + String(rec.endKwh, 3) + ",";
  json += "\"consumptionKwh\":" + String(rec.consumptionKwh, 3) + ",";
  json += "\"peakPowerW\":" + String(rec.peakPowerW, 1) + ",";
  json += "\"avgPowerW\":" + String(rec.avgPowerW, 1) + ",";
  json += "\"minVoltageV\":" + String(rec.minVoltageV, 1) + ",";
  json += "\"avgVoltageV\":" + String(rec.avgVoltageV, 1) + ",";
  json += "\"maxCurrentA\":" + String(rec.maxCurrentA, 2);
  json += "},";

  // Nhánh Nước
  json += "\"water\":{";
  json += "\"startM3\":" + String(rec.startM3, 4) + ",";
  json += "\"endM3\":" + String(rec.endM3, 4) + ",";
  json += "\"consumptionM3\":" + String(rec.consumptionM3, 4) + ",";
  json += "\"consumptionLiters\":" + String(rec.consumptionLiters, 1) + ",";
  json += "\"activeMinutes\":" + String(rec.activeSeconds / 60.0, 2) + ",";
  json += "\"avgFlowRateLpm\":" + String(rec.avgFlowRateLpm, 2) + ",";
  json += "\"peakFlowRateLpm\":" + String(rec.peakFlowRateLpm, 2);
  json += "},";

  // Flat fields tương thích ngược
  json += "\"voltage\":" + String(rec.avgVoltageV, 1) + ",";
  json += "\"current\":" + String(rec.maxCurrentA, 2) + ",";
  json += "\"power\":" + String(rec.avgPowerW, 1) + ",";
  json += "\"energyKwh\":" + String(rec.endKwh, 3) + ",";
  json += "\"flowRate\":" + String(rec.avgFlowRateLpm, 2) + ",";
  json += "\"totalLiters\":" + String(rec.endM3 * 1000.0, 2);
  json += "}";
  return json;
}

void flushOfflineQueue() {
  if (offlineQueueCount == 0 || WiFi.status() != WL_CONNECTED) {
    return;
  }

  Serial.printf("\n[OFFLINE] Dang gui bu %d ban ghi tu hang doi...\n", offlineQueueCount);
  while (offlineQueueCount > 0) {
    OfflineTelemetryRecord rec = offlineQueue[offlineQueueHead];
    String json = serializeTelemetryRecord(rec, true,
                                           offlineIntervalStarts[offlineQueueHead],
                                           offlineIntervalEnds[offlineQueueHead]);
    if (postJson(API_HOURLY_URL, json)) {
      offlineQueueHead = (offlineQueueHead + 1) % OFFLINE_QUEUE_SIZE;
      offlineQueueCount--;
      persistOfflineQueue();
      delay(200); // Tránh nghẽn server
    } else {
      Serial.println("[OFFLINE] Gui bu gap loi, tiep tuc luu hang doi.");
      break;
    }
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
  flowRate = (liters / elapsedSeconds) * 60.0F;

  if (flowRate > 0.05F) {
    activeSecondsThisPeriod += (unsigned long)elapsedSeconds;
    if (flowRate > peakFlowRateLpm) peakFlowRateLpm = flowRate;
  }

  sumFlowRateLpm += flowRate;
  waterSampleCount++;

  // Kiểm tra rò rỉ nước khẩn cấp (dòng chảy cực mạnh liên tục)
  if (flowRate > 15.0F && !inEmergencyState) {
    sendEmergencyEvent("LEAK_SUSPECTED", "Lưu lượng nước đột biến vượt ngưỡng 15 LPM");
  }
}

void measureElectric(unsigned long now) {
  const unsigned long elapsedMs = now - lastElectricMeasureTime;
  if (elapsedMs < ELECTRIC_MEASURE_INTERVAL_MS) {
    return;
  }
  lastElectricMeasureTime = now;

  float measuredVoltage = pzem.voltage();
  float measuredCurrent = pzem.current();
  float measuredPower = pzem.power();
  float measuredEnergy = pzem.energy();
  float measuredFrequency = pzem.frequency();
  float measuredPowerFactor = pzem.pf();

  if (isnan(measuredVoltage) || isnan(measuredCurrent) || isnan(measuredPower) || isnan(measuredEnergy)) {
    electricDataValid = false;
    return;
  }

  electricDataValid = true;
  voltage = measuredVoltage;
  current = measuredCurrent;
  power = measuredPower;
  energyKwh = measuredEnergy;
  if (periodStartEpoch != 0 && !periodEnergyBaselineValid) {
    periodStartKwh = measuredEnergy;
    periodEnergyBaselineValid = true;
  }
  frequency = isnan(measuredFrequency) ? 0.0F : measuredFrequency;
  powerFactor = isnan(measuredPowerFactor) ? 0.0F : measuredPowerFactor;

  if (power > peakPowerW) peakPowerW = power;
  sumPowerW += power;
  if (voltage < minVoltageV) minVoltageV = voltage;
  sumVoltageV += voltage;
  if (current > maxCurrentA) maxCurrentA = current;
  electricSampleCount++;

  // Kiểm tra quá tải điện khẩn cấp
  if ((voltage > 250.0F || power > 3500.0F) && !inEmergencyState) {
    sendEmergencyEvent("OVERLOAD", "Điện áp > 250V hoặc công suất > 3500W nguy hiểm");
  }

  // Kiểm tra phục hồi về trạng thái an toàn
  if (inEmergencyState) {
    if (power < 1000.0F && voltage < 235.0F && flowRate < 0.2F) {
      if (normalMetricSince == 0) {
        normalMetricSince = now;
      } else if (now - normalMetricSince >= 300000UL) { // 5 phút an toàn liên tục
        sendRecoveryEvent("Chỉ số điện nước đã trở lại ngưỡng an toàn liên tục 5 phút");
      }
    } else {
      normalMetricSince = 0;
    }
  }
}

void saveWaterTotal(unsigned long now) {
  if (now - lastWaterTotalSaveTime < SAVE_WATER_TOTAL_INTERVAL_MS) {
    return;
  }
  lastWaterTotalSaveTime = now;
  preferences.putFloat("totalLiters", totalLiters);
}

void sendHourlyReport(time_t intervalEndEpoch) {
  digitalWrite(STATUS_LED_PIN, HIGH);
  Serial.println("\n==================== GUI BAO CAO THEO GIO ====================");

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
  double avgFlowRateLpm = (waterSampleCount > 0) ? (sumFlowRateLpm / waterSampleCount) : (double)flowRate;

  char timeBuffer[30];
  formatUtc(intervalEndEpoch, timeBuffer, sizeof(timeBuffer));

  OfflineTelemetryRecord record;
  strncpy(record.timestamp, timeBuffer, sizeof(record.timestamp) - 1);
  record.timestamp[sizeof(record.timestamp) - 1] = '\0';
  record.seq = sequenceNumber++;
  preferences.putULong("sequence", sequenceNumber);
  record.startKwh = periodStartKwh;
  record.endKwh = currentKwh;
  record.consumptionKwh = consumptionKwh;
  record.peakPowerW = peakPowerW;
  record.avgPowerW = avgPowerW;
  record.minVoltageV = minVoltageV;
  record.avgVoltageV = avgVoltageV;
  record.maxCurrentA = maxCurrentA;
  record.startM3 = periodStartLiters / 1000.0;
  record.endM3 = currentLiters / 1000.0;
  record.consumptionM3 = consumptionM3;
  record.consumptionLiters = consumptionLiters;
  record.activeSeconds = activeSecondsThisPeriod;
  record.avgFlowRateLpm = avgFlowRateLpm;
  record.peakFlowRateLpm = peakFlowRateLpm;
  record.sampleCount = (int)(electricSampleCount + waterSampleCount);
  record.sensorReadOk = electricDataValid;
  record.rssi = WiFi.RSSI();

  String json = serializeTelemetryRecord(record, false, periodStartEpoch, intervalEndEpoch);
  Serial.println("[PAYLOAD]");
  Serial.println(json);

  bool sentSuccess = postJson(API_HOURLY_URL, json);
  if (sentSuccess) {
    Serial.println("Gui thanh cong bao cao dinh ky!");
    // Flush buffered records if any
    flushOfflineQueue();
  } else {
    Serial.println("Gui that bai! Luu vao hang doi offline ring-buffer de gui bu.");
    enqueueOfflineRecord(record, periodStartEpoch, intervalEndEpoch);
  }

  // Chốt điểm đầu cho chu kỳ tiếp theo
  periodStartKwh = currentKwh;
  periodStartLiters = currentLiters;
  periodEnergyBaselineValid = electricDataValid;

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

  preferences.begin("iot-meter", false);
  totalLiters = preferences.getFloat("totalLiters", 0.0F);
  sequenceNumber = preferences.getULong("sequence", 1);
  restoreOfflineQueue();
  Serial.printf("Khoi phuc tong nuoc tu Flash: %.3f L\n", totalLiters);

  pinMode(FLOW_SENSOR_PIN, INPUT_PULLUP);
  attachInterrupt(digitalPinToInterrupt(FLOW_SENSOR_PIN), pulseCounter, FALLING);

  connectWiFi();
  // TLS certificate validation needs a valid wall clock before replaying queued records.
  configTime(7 * 3600, 0, "pool.ntp.org", "time.google.com");
  if (WiFi.status() == WL_CONNECTED) {
    struct tm timeInfo;
    if (getLocalTime(&timeInfo, 10000)) {
      flushSafetyEvents();
      flushOfflineQueue();
    }
  }

  const unsigned long now = millis();
  lastWaterMeasureTime = now;
  lastElectricMeasureTime = now - ELECTRIC_MEASURE_INTERVAL_MS;
  lastHeartbeatTime = now;
  lastWaterTotalSaveTime = now;
  lastWiFiRetryTime = now;

  periodStartLiters = totalLiters;
  float initEnergy = pzem.energy();
  if (!isnan(initEnergy)) {
    periodStartKwh = initEnergy;
  }

  Serial.printf("Device: %s | Phong: %s | Chot du lieu moi dau gio VN | Heartbeat: 15 phut\n",
                DEVICE_ID, ROOM_CODE);
}

void loop() {
  const unsigned long now = millis();

  // 1. Đo nước mỗi 1 giây
  measureWater(now);

  // 2. Đo điện mỗi 2 giây
  measureElectric(now);

  // 3. Lưu tổng lít nước vào flash mỗi 60 giây
  saveWaterTotal(now);

  // Chot mau truoc cac thao tac Wi-Fi/HTTP co the chan vong lap.
  time_t wallClock = time(nullptr);
  if (wallClock >= CLOCK_VALID_AFTER) {
    if (periodStartEpoch == 0 || wallClock < periodStartEpoch) {
      beginWallClockPeriod(wallClock);
    } else if (wallClock >= nextHourEndEpoch) {
      time_t completedHourEnd = (wallClock / HOUR_SECONDS) * HOUR_SECONDS;
      sendHourlyReport(completedHourEnd);
      periodStartEpoch = completedHourEnd;
      nextHourEndEpoch = completedHourEnd + HOUR_SECONDS;
    }
  }

  // 4. Kết nối lại WiFi nếu mất
  if (WiFi.status() != WL_CONNECTED && now - lastWiFiRetryTime >= WIFI_RETRY_INTERVAL_MS) {
    lastWiFiRetryTime = now;
    connectWiFi();
    if (WiFi.status() == WL_CONNECTED) {
      flushSafetyEvents();
      flushOfflineQueue();
    }
  }

  if (WiFi.status() == WL_CONNECTED && time(nullptr) >= 1700000000
      && now - lastQueueRetryTime >= 60000UL) {
    lastQueueRetryTime = now;
    flushSafetyEvents();
    flushOfflineQueue();
  }

  // 5. Gửi Heartbeat mỗi 15 phút
  if (now - lastHeartbeatTime >= HEARTBEAT_INTERVAL_MS) {
    lastHeartbeatTime = now;
    sendHeartbeat();
  }

}
