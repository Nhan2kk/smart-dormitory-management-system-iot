package fit.se.smartdormitorymanagementsystemiot.models;

import java.time.Instant;
import java.util.ArrayList;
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
@Document(collection = "iot_hourly_telemetry")
@CompoundIndexes({
    @CompoundIndex(name = "device_hour_unique", def = "{'deviceId': 1, 'hourKey': 1}", unique = true),
    @CompoundIndex(name = "room_time_idx", def = "{'roomCode': 1, 'timestamp': -1}"),
    @CompoundIndex(name = "risk_status_idx", def = "{'riskProcessing.status': 1, 'riskProcessing.nextAttemptAt': 1, 'timestamp': 1}")
})
public class HourlyTelemetryDocument {

    @Id
    private String id;

    @Indexed
    private String deviceId;

    @Indexed
    private String roomCode;

    private String buildingCode;

    private Integer floor;

    private Integer occupantsCount;
    private Instant occupancyAsOf;
    private String simulationScenarioId;

    @Builder.Default
    private String dataSource = "REAL"; // REAL or SIMULATED

    @Indexed
    private Instant timestamp;

    @Indexed
    private String hourKey;

    @Builder.Default
    private String schemaVersion = "1.0.0";

    private Instant intervalStart;
    private Instant intervalEnd;

    @Builder.Default
    private Instant receivedAt = Instant.now();

    private Long sequenceNumber;
    private String firmwareVersion;
    private Integer rssi;
    private Long activeSeconds;
    private Integer sampleCount;

    @Builder.Default
    private Boolean sensorReadOk = true;

    @Builder.Default
    private Boolean isBackfill = false;

    @Builder.Default
    private List<String> qualityFlags = new ArrayList<>();

    private ElectricityReadingData electricity;
    private WaterReadingData water;

    @Builder.Default
    private RiskProcessingData riskProcessing = RiskProcessingData.builder()
            .status("PENDING")
            .build();

    @Builder.Default
    private Instant createdAt = Instant.now();

    @Builder.Default
    private Instant updatedAt = Instant.now();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElectricityReadingData {
        private Double startKwh;
        private Double endKwh;
        private Double consumptionKwh;
        private Double peakPowerW;
        private Double avgPowerW;
        private Double minVoltageV;
        private Double avgVoltageV;
        private Double maxCurrentA;
        private Double powerFactor;
        private Double frequency;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WaterReadingData {
        private Double startM3;
        private Double endM3;
        private Double consumptionM3;
        private Double consumptionLiters;
        private Double activeMinutes;
        private Long activeSeconds;
        private Double avgFlowRateLpm;
        private Double peakFlowRateLpm;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RiskProcessingData {
        @Builder.Default
        private String status = "PENDING"; // PENDING, PROCESSING, RETRY, PROCESSED, FAILED

        private Instant processedAt;
        private Instant nextAttemptAt;

        @Builder.Default
        private Integer attemptCount = 0;

        private Instant lockedAt;
        private String lockedBy;

        private Double ruleRisk;
        private Double mlElectricRisk;
        private Double mlWaterRisk;
        private Double deviceHealthRisk;
        private Double finalRiskScore;
        private List<String> reasons;
        private String modelVersion;
        private Boolean incidentCreated;
        private String incidentEventId;
        private String errorMessage;
    }
}
