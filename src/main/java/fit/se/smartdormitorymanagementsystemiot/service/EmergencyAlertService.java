package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument;
import fit.se.smartdormitorymanagementsystemiot.repository.AlertDeliveryRepository;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Sự cố khẩn cấp ESP32 báo ngay (quá tải, rò rỉ): đưa thẳng vào outbox cảnh báo, không chờ chấm điểm rủi ro.
 * Mỗi thiết bị/phòng/loại sự cố chỉ có một cảnh báo trong một giờ.
 */
@Service
public class EmergencyAlertService {
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HOUR_BUCKET = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private static final String REAL_DEVICE_ID = "ESP32_IOT_01";

    private final AlertDeliveryRepository alertDeliveryRepository;

    public EmergencyAlertService(AlertDeliveryRepository alertDeliveryRepository) {
        this.alertDeliveryRepository = alertDeliveryRepository;
    }

    /** Ghi nhận sự cố; trả về {@code status}, {@code message}, {@code eventId} cho thiết bị. */
    public Map<String, Object> receive(Map<String, Object> payload) {
        String deviceId = text(payload, "deviceId", REAL_DEVICE_ID);
        String roomCode = text(payload, "roomCode", "A101").toUpperCase();
        String type = normalizeType(text(payload, "type", "OVERLOAD"));
        String severity = text(payload, "severity", "DANGER");
        String message = text(payload, "message", "Cắt điện khẩn cấp do quá tải");

        String hourBucket = ZonedDateTime.now(VN_ZONE).format(HOUR_BUCKET);
        String eventId = String.format("EVT-%s-%s-%s-%s", hourBucket, deviceId, roomCode, type);
        if (alertDeliveryRepository.findByEventId(eventId).isPresent()) {
            return Map.of(
                    "status", "SUCCESS",
                    "message", "Sự kiện khẩn cấp đã được tiếp nhận trước đó",
                    "eventId", eventId);
        }

        Instant now = Instant.now();
        AlertDeliveryDocument.DetectionData detection = AlertDeliveryDocument.DetectionData.builder()
                .type(type)
                .severity(severity)
                .riskScore(1.0)
                .ruleRisk(1.0)
                .mlElectricRisk(0.0)
                .mlWaterRisk(0.0)
                .detectedAt(now)
                .readingIds(List.of())
                .reasons(List.of(message))
                .modelVersion("emergency_direct")
                .build();
        String dataSource = REAL_DEVICE_ID.equalsIgnoreCase(deviceId) ? "REAL" : "SIMULATED";
        alertDeliveryRepository.save(AlertDeliveryDocument.pending(eventId, deviceId, roomCode, dataSource, detection));

        return Map.of(
                "status", "SUCCESS",
                "message", "Đã tiếp nhận cảnh báo khẩn cấp và đưa vào hàng đợi thông báo outbox",
                "eventId", eventId);
    }

    /** Đổi tên loại sự cố của firmware cũ về tên chuẩn của hệ thống. */
    private static String normalizeType(String rawType) {
        String type = rawType.toUpperCase(Locale.ROOT);
        return switch (type) {
            case "OVERLOAD_DANGER", "POWER_OVERLOAD" -> "OVERLOAD";
            case "WATER_LEAKAGE_CRITICAL", "NIGHT_WATER_LEAK" -> "LEAK_SUSPECTED";
            default -> type;
        };
    }

    private static String text(Map<String, Object> payload, String key, String fallback) {
        Object value = payload.get(key);
        return value != null ? String.valueOf(value) : fallback;
    }
}
