package fit.se.smartdormitorymanagementsystemiot.models;

import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "iot_alert_deliveries")
@CompoundIndexes({
    @CompoundIndex(name = "delivery_status_next_attempt_idx", def = "{'delivery.status': 1, 'delivery.nextAttemptAt': 1}"),
    @CompoundIndex(name = "room_detected_idx", def = "{'roomCode': 1, 'detection.detectedAt': -1}")
})
public class AlertDeliveryDocument {

    @Id
    private String id;

    @Indexed(unique = true)
    private String eventId;

    @Indexed
    private String deviceId;

    @Indexed
    private String roomCode;

    @Builder.Default
    private String dataSource = "REAL";

    private DetectionData detection;

    @Builder.Default
    private DeliveryData delivery = DeliveryData.builder()
            .status("PENDING")
            .attemptCount(0)
            .nextAttemptAt(Instant.now())
            .build();

    @Builder.Default
    private Instant createdAt = Instant.now();

    @Builder.Default
    private Instant updatedAt = Instant.now();

    /** Cảnh báo mới chờ gửi về server; {@code eventId} đồng thời là id để chống tạo trùng. */
    public static AlertDeliveryDocument pending(
            String eventId, String deviceId, String roomCode, String dataSource, DetectionData detection) {
        return AlertDeliveryDocument.builder()
                .id(eventId)
                .eventId(eventId)
                .deviceId(deviceId)
                .roomCode(roomCode)
                .dataSource(dataSource)
                .detection(detection)
                .build();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DetectionData {
        private String type;
        private String severity;
        private Double riskScore;
        private Double ruleRisk;
        private Double mlElectricRisk;
        private Double mlWaterRisk;
        private Instant detectedAt;
        private List<String> readingIds;
        private List<String> reasons;
        private String modelVersion;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DeliveryData {
        @Builder.Default
        private String status = "PENDING"; // PENDING, RETRY, SENT, FAILED

        @Builder.Default
        private int attemptCount = 0;

        private Instant nextAttemptAt;
        private Instant lastAttemptAt;
        private Instant deliveredAt;
        private String lastError;
    }
}
