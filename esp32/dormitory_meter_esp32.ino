#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <PZEM004Tv30.h>
#include <Preferences.h>
#include <time.h>
#include <math.h>
#include "mqtt_client.h"

// Wi-Fi, khoa thiet bi, root CA va mat khau MQTT nam trong secrets.h (copy tu secrets.example.h).
// Khong commit secrets.h.
#include "secrets.h"

#ifndef IOT_MQTT_URI
#define IOT_MQTT_URI "mqtts://sdms-server.duckdns.org:8883"
#endif
#ifndef IOT_MQTT_PASSWORD
#define IOT_MQTT_PASSWORD ""
#endif

// ============================================================
// 1. CẤU HÌNH WIFI VÀ BACKEND SERVER
// ============================================================
const char* WIFI_SSID         = IOT_WIFI_SSID;
const char* WIFI_PASSWORD     = IOT_WIFI_PASSWORD;

// URL Server chính Spring Boot (HTTPS: đường dự phòng khi MQTT lỗi, hoặc đường chính ở chế độ HTTP_ONLY)
const char* API_HOURLY_URL    = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/hourly";
const char* API_HEARTBEAT_URL = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/heartbeat";
const char* API_EMERGENCY_URL = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/emergency";
const char* API_RECOVERY_URL  = "https://sdms-server.duckdns.org/api/sdms/v1/iot/telemetry/recovery";

// Khóa bí mật xác thực thiết bị (Khớp với IOT_DEVICE_KEY trong .env của Server & IoT)
const char* DEVICE_SECRET_KEY = IOT_DEVICE_SECRET;
const char* TLS_ROOT_CA       = IOT_TLS_ROOT_CA;

// MQTT: username = DEVICE_ID, mật khẩu cấp bằng deploy/mosquitto/manage-device.sh
const char* MQTT_URI          = IOT_MQTT_URI;
const char* MQTT_PASSWORD     = IOT_MQTT_PASSWORD;
const char* MQTT_TOPIC_PREFIX = "sdms/v1";

const char* DEVICE_ID         = "ESP32_IOT_01";
const char* ROOM_CODE         = "A101";
const char* BUILDING_CODE     = "A";
const int   FLOOR_NUMBER      = 1;
const int   OCCUPANTS_COUNT   = 4;
const char* FIRMWARE_VERSION  = "v1.3.0-mqtt";
const char* SCHEMA_VERSION    = "1.1.0";

// Kênh gửi: MQTT_WITH_HTTPS_FALLBACK (mặc định), MQTT_ONLY, hoặc HTTP_ONLY để quay về như trước.
enum class TransportMode { HTTP_ONLY, MQTT_ONLY, MQTT_WITH_HTTPS_FALLBACK };
constexpr TransportMode TRANSPORT_MODE = TransportMode::MQTT_WITH_HTTPS_FALLBACK;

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
constexpr unsigned long SEND_RETRY_INTERVAL_MS       = 60000UL;   // gửi lại khi cả MQTT và HTTPS đều lỗi
constexpr unsigned long SAFETY_ACK_TIMEOUT_MS        = 5000UL;    // sự cố: chờ ACK ngắn rồi chuyển HTTPS
constexpr unsigned long HOURLY_ACK_TIMEOUT_MS        = 20000UL;
constexpr int MQTT_KEEPALIVE_SECONDS                 = 60;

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

// Mốc đầu giờ đọc lại từ Flash sau khi khởi động (mất điện giữa giờ thì đo tiếp giờ đó).
time_t restoredPeriodEpoch = 0;
double restoredPeriodKwh = 0.0;
double restoredPeriodLiters = 0.0;
bool deviceRestartedThisPeriod = false;

// ============================================================
// 4. HÀNG ĐỢI OFFLINE RING BUFFER (24 BẢN GHI CHO 24 GIỜ)
// Mọi bản ghi giờ đều vào hàng đợi trước, chỉ xóa khi server xác nhận (ACK MQTT hoặc HTTPS 2xx).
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

constexpr uint8_t RECORD_FLAG_DEVICE_RESTARTED = 0x01;

constexpr int OFFLINE_QUEUE_SIZE = 24;
OfflineTelemetryRecord offlineQueue[OFFLINE_QUEUE_SIZE];
// Kept outside the old record layout so queued reports survive a firmware upgrade.
time_t offlineIntervalStarts[OFFLINE_QUEUE_SIZE] = {};
time_t offlineIntervalEnds[OFFLINE_QUEUE_SIZE] = {};
uint8_t offlineRecordFlags[OFFLINE_QUEUE_SIZE] = {};
int offlineQueueCount = 0;
int offlineQueueHead = 0;
constexpr int SAFETY_QUEUE_SIZE = 4;

// ============================================================
// 5. KÊNH GỬI MQTT + HTTPS DỰ PHÒNG
// ============================================================
esp_mqtt_client_handle_t mqttClient = nullptr;
volatile bool mqttConnected = false;
char mqttUplinkPrefix[96];
char mqttAckTopic[96];
char mqttStatusTopic[96];

struct AckEvent {
  char messageId[64];
  char status[16];
};
QueueHandle_t ackQueue = nullptr;

// Một bản tin đang chờ ACK; hai làn riêng để sự cố an toàn không phải chờ số đo giờ.
struct SendLane {
  bool awaitingAck;
  char messageId[64];
  unsigned long sentAt;
  unsigned long nextAttemptAt;
  bool fallbackNow;
};
SendLane safetyLane = {};
SendLane hourlyLane = {};

bool usesMqtt() {
  return TRANSPORT_MODE != TransportMode::HTTP_ONLY && strlen(MQTT_PASSWORD) > 0;
}

bool allowsHttps() {
  return TRANSPORT_MODE != TransportMode::MQTT_ONLY || strlen(MQTT_PASSWORD) == 0;
}

bool clockValid() {
  return time(nullptr) >= CLOCK_VALID_AFTER;
}

String nextMessageId() {
  String id = String(DEVICE_ID) + "-" + String(sequenceNumber++);
  preferences.putULong("sequence", sequenceNumber);
  return id;
}

void enqueueSafetyEvent(const char* url, const String& payload) {
  int count = constrain(preferences.getInt("safetyCount", 0), 0, SAFETY_QUEUE_SIZE);
  int head = constrain(preferences.getInt("safetyHead", 0), 0, SAFETY_QUEUE_SIZE - 1);
  int slot = (head + count) % SAFETY_QUEUE_SIZE;
  if (count == SAFETY_QUEUE_SIZE) {
    slot = head;
    head = (head + 1) % SAFETY_QUEUE_SIZE;
    Serial.println("[SAFETY] Hang doi su co day, da ghi de su kien cu nhat.");
  } else {
    count++;
  }
  preferences.putString(("safetyUrl" + String(slot)).c_str(), url);
  preferences.putString(("safetyBody" + String(slot)).c_str(), payload);
  preferences.putInt("safetyCount", count);
  preferences.putInt("safetyHead", head);
}

bool peekSafetyEvent(String& url, String& body) {
  int count = constrain(preferences.getInt("safetyCount", 0), 0, SAFETY_QUEUE_SIZE);
  if (count == 0) return false;
  int head = constrain(preferences.getInt("safetyHead", 0), 0, SAFETY_QUEUE_SIZE - 1);
  url = preferences.getString(("safetyUrl" + String(head)).c_str(), "");
  body = preferences.getString(("safetyBody" + String(head)).c_str(), "");
  return true;
}

void dropSafetyHead() {
  int count = constrain(preferences.getInt("safetyCount", 0), 0, SAFETY_QUEUE_SIZE);
  if (count == 0) return;
  int head = constrain(preferences.getInt("safetyHead", 0), 0, SAFETY_QUEUE_SIZE - 1);
  preferences.remove(("safetyUrl" + String(head)).c_str());
  preferences.remove(("safetyBody" + String(head)).c_str());
  preferences.putInt("safetyHead", (head + 1) % SAFETY_QUEUE_SIZE);
  preferences.putInt("safetyCount", count - 1);
}

void persistOfflineQueue() {
  preferences.putBytes("offlineQueue", offlineQueue, sizeof(offlineQueue));
  preferences.putBytes("offlineStart", offlineIntervalStarts, sizeof(offlineIntervalStarts));
  preferences.putBytes("offlineEnd", offlineIntervalEnds, sizeof(offlineIntervalEnds));
  preferences.putBytes("offlineFlags", offlineRecordFlags, sizeof(offlineRecordFlags));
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
    if (preferences.getBytesLength("offlineFlags") == sizeof(offlineRecordFlags)) {
      preferences.getBytes("offlineFlags", offlineRecordFlags, sizeof(offlineRecordFlags));
    }
  }
}

void dropOfflineHead() {
  if (offlineQueueCount == 0) return;
  offlineQueueHead = (offlineQueueHead + 1) % OFFLINE_QUEUE_SIZE;
  offlineQueueCount--;
  persistOfflineQueue();
}

// Mốc đầu giờ lưu Flash mỗi giờ một lần: mất điện rồi có điện lại trong cùng giờ thì đo tiếp giờ đó.
void persistPeriodBaseline() {
  preferences.putLong64("pStartEp", (int64_t)periodStartEpoch);
  preferences.putDouble("pStartKwh", periodStartKwh);
  preferences.putDouble("pStartL", periodStartLiters);
  preferences.putBool("pKwhValid", periodEnergyBaselineValid);
}

void restorePeriodBaseline() {
  if (!preferences.getBool("pKwhValid", false)) return;
  restoredPeriodEpoch = (time_t)preferences.getLong64("pStartEp", 0);
  restoredPeriodKwh = preferences.getDouble("pStartKwh", 0.0);
  restoredPeriodLiters = preferences.getDouble("pStartL", 0.0);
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

double currentMeterKwh() {
  if (electricDataValid) return energyKwh;
  float meterEnergy = pzem.energy();
  return isnan(meterEnergy) ? NAN : (double)meterEnergy;
}

void beginWallClockPeriod(time_t epoch) {
  // Khởi động lại trong cùng giờ đã lưu: đo tiếp giờ đó để bản ghi giờ đủ kWh.
  if (restoredPeriodEpoch > 0 && restoredPeriodEpoch <= epoch
      && restoredPeriodEpoch / HOUR_SECONDS == epoch / HOUR_SECONDS) {
    double meter = currentMeterKwh();
    periodStartEpoch = restoredPeriodEpoch;
    nextHourEndEpoch = (restoredPeriodEpoch / HOUR_SECONDS + 1) * HOUR_SECONDS;
    periodStartLiters = restoredPeriodLiters <= totalLiters ? restoredPeriodLiters : totalLiters;
    // Chỉ số nhỏ hơn mốc đã lưu nghĩa là công tơ bị reset: lấy chỉ số hiện tại làm mốc.
    periodStartKwh = (!isnan(meter) && meter + 0.001 < restoredPeriodKwh) ? meter : restoredPeriodKwh;
    periodEnergyBaselineValid = true;
    deviceRestartedThisPeriod = true;
    restoredPeriodEpoch = 0;
    Serial.printf("[CLOCK] Khoi dong lai trong gio, do tiep tu %ld (moc %.3f kWh)\n",
                  (long)periodStartEpoch, periodStartKwh);
  } else {
    // Sang giờ khác: phần điện của giờ bị gián đoạn không gửi theo giờ; khi chốt kỳ server vẫn tính
    // theo chỉ số công tơ cộng dồn nên không thiếu kWh.
    restoredPeriodEpoch = 0;
    deviceRestartedThisPeriod = false;
    periodStartEpoch = epoch;
    nextHourEndEpoch = (epoch / HOUR_SECONDS + 1) * HOUR_SECONDS;
    periodStartLiters = totalLiters;
    periodEnergyBaselineValid = false;
    double meter = currentMeterKwh();
    if (!isnan(meter)) {
      periodStartKwh = meter;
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
  persistPeriodBaseline();
  Serial.printf("[CLOCK] Bat dau khoang do luc %ld, chot luc %ld\n",
                (long)periodStartEpoch, (long)nextHourEndEpoch);
}

// Trả về mã HTTP; 0 nếu chưa gửi được (chưa có mạng/đồng hồ/CA).
int postJson(const char* url, const String& jsonPayload) {
  if (WiFi.status() != WL_CONNECTED) {
    return 0;
  }

  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);

  WiFiClient client;
  WiFiClientSecure clientSecure;
  bool isHttps = String(url).startsWith("https://");
  bool beginSuccess = false;

  if (isHttps) {
    if (!clockValid()) {
      Serial.println("[TLS] Dang cho dong bo NTP truoc khi xac thuc chung chi.");
      return 0;
    }
    if (strlen(TLS_ROOT_CA) == 0) {
      Serial.println("[TLS] Chua cau hinh root CA trong secrets.h; tu choi ket noi khong an toan.");
      return 0;
    }
    clientSecure.setCACert(TLS_ROOT_CA);
    beginSuccess = http.begin(clientSecure, url);
  } else {
    beginSuccess = http.begin(client, url);
  }

  if (!beginSuccess) {
    return 0;
  }

  http.addHeader("Content-Type", "application/json");
  http.addHeader("X-Device-Key", DEVICE_SECRET_KEY);

  int httpCode = http.POST(jsonPayload);
  if (httpCode >= 200 && httpCode < 300) {
    Serial.printf("[HTTP %d] POST %s thanh cong!\n", httpCode, url);
  } else {
    Serial.printf("[HTTP %d] POST %s that bai: %s\n", httpCode, url, http.getString().c_str());
  }
  http.end();
  return httpCode;
}

// 2xx: đã lưu. 400/404/409/422: dữ liệu/thiết bị sai, gửi lại vô ích. Còn lại (401, 5xx, lỗi mạng): giữ lại.
bool isFinalHttpResult(int httpCode) {
  return (httpCode >= 200 && httpCode < 300)
      || httpCode == 400 || httpCode == 404 || httpCode == 409 || httpCode == 422;
}

// ---------------------------- MQTT ----------------------------

bool extractJsonString(const char* json, int length, const char* key, char* out, size_t outSize) {
  String source(json, length);
  String marker = String("\"") + key + "\":\"";
  int start = source.indexOf(marker);
  if (start < 0) return false;
  start += marker.length();
  int end = source.indexOf('"', start);
  if (end < 0 || (size_t)(end - start) >= outSize) return false;
  source.substring(start, end).toCharArray(out, outSize);
  return true;
}

// Chạy trong task của esp-mqtt: chỉ chuyển ACK sang loop() qua hàng đợi, không đụng Flash ở đây.
void onMqttEvent(void* handlerArgs, esp_event_base_t base, int32_t eventId, void* eventData) {
  esp_mqtt_event_handle_t event = static_cast<esp_mqtt_event_handle_t>(eventData);
  switch ((esp_mqtt_event_id_t)eventId) {
    case MQTT_EVENT_CONNECTED:
      mqttConnected = true;
      esp_mqtt_client_subscribe(event->client, mqttAckTopic, 1);
      esp_mqtt_client_publish(event->client, mqttStatusTopic, "online", 0, 1, 1);
      break;
    case MQTT_EVENT_DISCONNECTED:
      mqttConnected = false;
      break;
    case MQTT_EVENT_DATA: {
      if (event->current_data_offset != 0 || event->data_len != event->total_data_len) break;
      if (event->topic_len != (int)strlen(mqttAckTopic)
          || strncmp(event->topic, mqttAckTopic, event->topic_len) != 0) break;
      AckEvent ack = {};
      if (extractJsonString(event->data, event->data_len, "messageId", ack.messageId, sizeof(ack.messageId))
          && extractJsonString(event->data, event->data_len, "status", ack.status, sizeof(ack.status))) {
        xQueueSend(ackQueue, &ack, 0);
      }
      break;
    }
    default:
      break;
  }
}

void startMqttIfReady() {
  if (mqttClient != nullptr || !usesMqtt() || WiFi.status() != WL_CONNECTED || !clockValid()) return;
  if (strlen(TLS_ROOT_CA) == 0) return;

  esp_mqtt_client_config_t config = {};
  config.broker.address.uri = MQTT_URI;
  config.broker.verification.certificate = TLS_ROOT_CA;
  config.credentials.client_id = DEVICE_ID;
  config.credentials.username = DEVICE_ID;
  config.credentials.authentication.password = MQTT_PASSWORD;
  config.session.keepalive = MQTT_KEEPALIVE_SECONDS;
  // Giữ phiên để ACK QoS 1 gửi trong lúc mất kết nối vẫn tới được thiết bị.
  config.session.disable_clean_session = true;
  // Mất điện/mất mạng: broker tự phát "offline" (giữ lại) cho Backend.
  config.session.last_will.topic = mqttStatusTopic;
  config.session.last_will.msg = "offline";
  config.session.last_will.msg_len = 7;
  config.session.last_will.qos = 1;
  config.session.last_will.retain = 1;
  config.network.reconnect_timeout_ms = 10000;
  config.network.timeout_ms = 10000;

  mqttClient = esp_mqtt_client_init(&config);
  if (mqttClient == nullptr) {
    Serial.println("[MQTT] Khong khoi tao duoc client, dung HTTPS.");
    return;
  }
  esp_mqtt_client_register_event(mqttClient, MQTT_EVENT_ANY, onMqttEvent, nullptr);
  esp_mqtt_client_start(mqttClient);
  Serial.printf("[MQTT] Dang ket noi %s\n", MQTT_URI);
}

bool mqttPublish(const char* kind, const String& payload) {
  if (mqttClient == nullptr || !mqttConnected) return false;
  String topic = String(mqttUplinkPrefix) + kind;
  int id = esp_mqtt_client_publish(mqttClient, topic.c_str(), payload.c_str(), payload.length(), 1, 0);
  if (id < 0) {
    Serial.printf("[MQTT] Publish %s that bai\n", kind);
    return false;
  }
  return true;
}

const char* kindFromUrl(const String& url) {
  if (url.endsWith("/emergency")) return "emergency";
  if (url.endsWith("/recovery")) return "recovery";
  return "hourly";
}

bool hasMessageId(const String& body, char* out, size_t outSize) {
  return extractJsonString(body.c_str(), body.length(), "messageId", out, outSize);
}

bool isFinalAck(const char* status) {
  return strcmp(status, "ACCEPTED") == 0 || strcmp(status, "DUPLICATE") == 0 || strcmp(status, "REJECTED") == 0;
}

void processAcks() {
  if (ackQueue == nullptr) return;
  AckEvent ack;
  while (xQueueReceive(ackQueue, &ack, 0) == pdTRUE) {
    if (!isFinalAck(ack.status)) continue;
    if (safetyLane.awaitingAck && strcmp(ack.messageId, safetyLane.messageId) == 0) {
      Serial.printf("[ACK] %s %s\n", ack.messageId, ack.status);
      safetyLane.awaitingAck = false;
      dropSafetyHead();
    } else if (hourlyLane.awaitingAck && strcmp(ack.messageId, hourlyLane.messageId) == 0) {
      Serial.printf("[ACK] %s %s\n", ack.messageId, ack.status);
      hourlyLane.awaitingAck = false;
      dropOfflineHead();
    }
  }
}

// Gửi bản tin đầu hàng đợi của một làn: MQTT trước, quá hạn ACK thì HTTPS, lỗi cả hai thì chờ lần sau.
// Trả về true khi bản tin đã xong (được xác nhận qua HTTPS) để làn xóa khỏi hàng đợi.
bool sendFromLane(SendLane& lane, const char* kind, const char* url, const String& body,
                  unsigned long ackTimeoutMs, unsigned long now) {
  if (lane.awaitingAck) {
    if (now - lane.sentAt < ackTimeoutMs) return false;
    Serial.printf("[MQTT] Chua nhan ACK %s sau %lu ms\n", lane.messageId, ackTimeoutMs);
    lane.awaitingAck = false;
    lane.fallbackNow = allowsHttps();
    if (!lane.fallbackNow) lane.nextAttemptAt = now + SEND_RETRY_INTERVAL_MS;
  }
  if (!lane.fallbackNow && (long)(now - lane.nextAttemptAt) < 0) return false;

  char messageId[64] = "";
  bool tracked = hasMessageId(body, messageId, sizeof(messageId));
  if (!lane.fallbackNow && usesMqtt() && mqttConnected && tracked && mqttPublish(kind, body)) {
    strncpy(lane.messageId, messageId, sizeof(lane.messageId) - 1);
    lane.messageId[sizeof(lane.messageId) - 1] = '\0';
    lane.sentAt = now;
    lane.awaitingAck = true;
    return false;
  }

  lane.fallbackNow = false;
  if (allowsHttps()) {
    int httpCode = postJson(url, body);
    if (isFinalHttpResult(httpCode)) return true;
  }
  lane.nextAttemptAt = now + SEND_RETRY_INTERVAL_MS;
  return false;
}

String serializeTelemetryRecord(const OfflineTelemetryRecord& rec, bool isBackfill,
                                time_t intervalStart, time_t intervalEnd, uint8_t flags);

// Làn tới lượt xử lý chưa (hết hạn chờ ACK, cần chuyển HTTPS, hoặc đến giờ thử lại) — kiểm tra trước để
// không dựng JSON/đọc Flash ở mỗi vòng loop().
bool laneDue(const SendLane& lane, unsigned long ackTimeoutMs, unsigned long now) {
  if (lane.awaitingAck) return now - lane.sentAt >= ackTimeoutMs;
  return lane.fallbackNow || (long)(now - lane.nextAttemptAt) >= 0;
}

void pumpOutbox(unsigned long now) {
  processAcks();
  if (WiFi.status() != WL_CONNECTED || !clockValid()) return;

  String url;
  String body;
  if (laneDue(safetyLane, SAFETY_ACK_TIMEOUT_MS, now) && peekSafetyEvent(url, body)) {
    if (url.isEmpty() || body.isEmpty()) {
      dropSafetyHead();
    } else if (sendFromLane(safetyLane, kindFromUrl(url), url.c_str(), body, SAFETY_ACK_TIMEOUT_MS, now)) {
      dropSafetyHead();
    }
  }

  if (offlineQueueCount > 0 && laneDue(hourlyLane, HOURLY_ACK_TIMEOUT_MS, now)) {
    const OfflineTelemetryRecord& rec = offlineQueue[offlineQueueHead];
    const bool isBackfill = offlineIntervalEnds[offlineQueueHead] < periodStartEpoch;
    String json = serializeTelemetryRecord(rec, isBackfill, offlineIntervalStarts[offlineQueueHead],
                                           offlineIntervalEnds[offlineQueueHead],
                                           offlineRecordFlags[offlineQueueHead]);
    if (sendFromLane(hourlyLane, "hourly", API_HOURLY_URL, json, HOURLY_ACK_TIMEOUT_MS, now)) {
      dropOfflineHead();
    }
  }
}

// ---------------------------- Bản tin ----------------------------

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

  // Heartbeat không cần ACK hay gửi bù: mất một lần thì lần sau bù.
  if (!(usesMqtt() && mqttPublish("heartbeat", json)) && allowsHttps()) {
    postJson(API_HEARTBEAT_URL, json);
  }
}

String safetyEventJson(const char* type, const char* extraKey, const char* extraValue) {
  String json = "{";
  json += "\"messageId\":\"" + nextMessageId() + "\",";
  json += "\"schemaVersion\":\"" + String(SCHEMA_VERSION) + "\",";
  json += "\"timeSynced\":" + String(clockValid() ? "true" : "false") + ",";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"type\":\"" + String(type) + "\",";
  json += String("\"") + extraKey + "\":\"" + String(extraValue) + "\",";
  json += "\"voltage\":" + String(voltage, 1) + ",";
  json += "\"power\":" + String(power, 1) + ",";
  json += "\"flowRate\":" + String(flowRate, 2);
  json += "}";
  return json;
}

void sendEmergencyEvent(const char* type, const char* message) {
  Serial.printf("\n[EMERGENCY] Kich hoat su co khan cap: %s (%s)\n", type, message);
  String json = safetyEventJson(type, "message", message);
  json.replace("\"type\":", "\"severity\":\"DANGER\",\"type\":");

  inEmergencyState = true;
  strncpy(currentEmergencyType, type, sizeof(currentEmergencyType) - 1);
  currentEmergencyType[sizeof(currentEmergencyType) - 1] = '\0';
  emergencyTriggeredAt = millis();
  normalMetricSince = 0;
  // Lưu Flash trước rồi gửi ngay ở vòng lặp: mất điện/mất mạng vẫn không mất sự kiện.
  enqueueSafetyEvent(API_EMERGENCY_URL, json);
  pumpOutbox(millis());
}

void sendRecoveryEvent(const char* reason) {
  Serial.printf("\n[RECOVERY] Gui su kien phuc hoi: %s\n", reason);
  String json = safetyEventJson(currentEmergencyType, "reason", reason);

  inEmergencyState = false;
  enqueueSafetyEvent(API_RECOVERY_URL, json);
  currentEmergencyType[0] = '\0';
  pumpOutbox(millis());
}

void enqueueOfflineRecord(const OfflineTelemetryRecord& rec, time_t intervalStart, time_t intervalEnd,
                          uint8_t flags) {
  if (offlineQueueCount < OFFLINE_QUEUE_SIZE) {
    int tail = (offlineQueueHead + offlineQueueCount) % OFFLINE_QUEUE_SIZE;
    offlineQueue[tail] = rec;
    offlineIntervalStarts[tail] = intervalStart;
    offlineIntervalEnds[tail] = intervalEnd;
    offlineRecordFlags[tail] = flags;
    offlineQueueCount++;
    Serial.printf("[QUEUE] Da luu ban ghi vao hang doi (%d/%d)\n", offlineQueueCount, OFFLINE_QUEUE_SIZE);
  } else {
    // Ring buffer ghi đè phần tử cũ nhất (đang chờ ACK thì bỏ chờ, ACK cũ không còn khớp).
    if (hourlyLane.awaitingAck) hourlyLane.awaitingAck = false;
    offlineQueue[offlineQueueHead] = rec;
    offlineIntervalStarts[offlineQueueHead] = intervalStart;
    offlineIntervalEnds[offlineQueueHead] = intervalEnd;
    offlineRecordFlags[offlineQueueHead] = flags;
    offlineQueueHead = (offlineQueueHead + 1) % OFFLINE_QUEUE_SIZE;
    Serial.println("[QUEUE] Hang doi day, da ghi de ban ghi cu nhat.");
  }
  persistOfflineQueue();
}

String serializeTelemetryRecord(const OfflineTelemetryRecord& rec, bool isBackfill,
                                time_t intervalStart, time_t intervalEnd, uint8_t flags) {
  String qualityFlags = "";
  String json = "{";
  json += "\"messageId\":\"" + String(DEVICE_ID) + "-" + String(rec.seq) + "\",";
  json += "\"deviceId\":\"" + String(DEVICE_ID) + "\",";
  json += "\"timestamp\":\"" + String(rec.timestamp) + "\",";
  if (intervalStart > 0 && intervalEnd > intervalStart) {
    char startBuffer[30];
    formatUtc(intervalStart, startBuffer, sizeof(startBuffer));
    json += "\"intervalStart\":\"" + String(startBuffer) + "\",";
    json += "\"intervalEnd\":\"" + String(rec.timestamp) + "\",";
    const time_t duration = intervalEnd - intervalStart;
    if (duration < HOUR_SECONDS - 50) {
      qualityFlags += "\"PARTIAL_INTERVAL\"";
    } else if (duration > HOUR_SECONDS + 50) {
      qualityFlags += "\"LONG_INTERVAL\"";
    }
  }
  if (flags & RECORD_FLAG_DEVICE_RESTARTED) {
    if (qualityFlags.length() > 0) qualityFlags += ",";
    qualityFlags += "\"DEVICE_RESTARTED\"";
  }
  if (qualityFlags.length() > 0) {
    json += "\"qualityFlags\":[" + qualityFlags + "],";
  }
  json += "\"roomCode\":\"" + String(ROOM_CODE) + "\",";
  json += "\"buildingCode\":\"" + String(BUILDING_CODE) + "\",";
  json += "\"floor\":" + String(FLOOR_NUMBER) + ",";
  json += "\"occupantsCount\":" + String(OCCUPANTS_COUNT) + ",";
  json += "\"schemaVersion\":\"" + String(SCHEMA_VERSION) + "\",";
  json += "\"timeSynced\":true,";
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
    persistPeriodBaseline();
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

  const uint8_t flags = deviceRestartedThisPeriod ? RECORD_FLAG_DEVICE_RESTARTED : 0;
  Serial.println("[PAYLOAD]");
  Serial.println(serializeTelemetryRecord(record, false, periodStartEpoch, intervalEndEpoch, flags));

  // Lưu Flash trước, chỉ xóa khi server xác nhận (ACK MQTT hoặc HTTPS 2xx).
  enqueueOfflineRecord(record, periodStartEpoch, intervalEndEpoch, flags);

  // Chốt điểm đầu cho chu kỳ tiếp theo
  periodStartKwh = currentKwh;
  periodStartLiters = currentLiters;
  periodEnergyBaselineValid = electricDataValid;
  deviceRestartedThisPeriod = false;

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
  restorePeriodBaseline();
  Serial.printf("Khoi phuc tong nuoc tu Flash: %.3f L\n", totalLiters);

  snprintf(mqttUplinkPrefix, sizeof(mqttUplinkPrefix), "%s/devices/%s/up/", MQTT_TOPIC_PREFIX, DEVICE_ID);
  snprintf(mqttAckTopic, sizeof(mqttAckTopic), "%s/devices/%s/ack", MQTT_TOPIC_PREFIX, DEVICE_ID);
  snprintf(mqttStatusTopic, sizeof(mqttStatusTopic), "%s/devices/%s/status", MQTT_TOPIC_PREFIX, DEVICE_ID);
  ackQueue = xQueueCreate(8, sizeof(AckEvent));

  pinMode(FLOW_SENSOR_PIN, INPUT_PULLUP);
  attachInterrupt(digitalPinToInterrupt(FLOW_SENSOR_PIN), pulseCounter, FALLING);

  connectWiFi();
  // TLS certificate validation needs a valid wall clock before replaying queued records.
  configTime(7 * 3600, 0, "pool.ntp.org", "time.google.com");
  if (WiFi.status() == WL_CONNECTED) {
    struct tm timeInfo;
    getLocalTime(&timeInfo, 10000);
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

  Serial.printf("Device: %s | Phong: %s | Chot du lieu moi dau gio VN | Heartbeat: 15 phut | Kenh: %s\n",
                DEVICE_ID, ROOM_CODE,
                usesMqtt() ? (allowsHttps() ? "MQTT + HTTPS du phong" : "MQTT") : "HTTPS");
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
      persistPeriodBaseline();
    }
  }

  // 4. Kết nối lại WiFi nếu mất
  if (WiFi.status() != WL_CONNECTED && now - lastWiFiRetryTime >= WIFI_RETRY_INTERVAL_MS) {
    lastWiFiRetryTime = now;
    connectWiFi();
  }

  // 5. MQTT (esp-mqtt tự kết nối lại) và gửi hàng đợi: sự cố trước, số đo giờ sau
  startMqttIfReady();
  pumpOutbox(now);

  // 6. Gửi Heartbeat mỗi 15 phút
  if (now - lastHeartbeatTime >= HEARTBEAT_INTERVAL_MS) {
    lastHeartbeatTime = now;
    sendHeartbeat();
  }

}
