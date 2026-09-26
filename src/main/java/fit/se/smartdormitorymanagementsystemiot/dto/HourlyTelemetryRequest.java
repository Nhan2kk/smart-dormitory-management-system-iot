package fit.se.smartdormitorymanagementsystemiot.dto;

import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HourlyTelemetryRequest {
    @NotBlank(message = "deviceId không được để trống")
    private String deviceId;

    private Instant timestamp;
    private Instant intervalStart;
    private Instant intervalEnd;

    private String roomId;
    private String roomCode;
    private String buildingCode;
    private Integer floor;
    private Integer occupantsCount;

    private String schemaVersion;
    private Long sequenceNumber;
    private String firmwareVersion;
    private Integer rssi;
    private Long activeSeconds;
    private Integer sampleCount;
    private Boolean sensorReadOk;
    private Boolean isBackfill;
    private List<String> qualityFlags;

    private ElectricityPayload electricity;
    private WaterPayload water;

    // Flat fields tương thích trực tiếp với payload từ ESP32
    private Double voltage;
    private Double current;
    private Double power;
    private Double energyKwh;
    private Double frequency;
    private Double powerFactor;
    private Double flowRate;
    private Double totalLiters;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElectricityPayload {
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
    public static class WaterPayload {
        private Double startM3;
        private Double endM3;
        private Double consumptionM3;
        private Double consumptionLiters;
        private Double activeMinutes;
        private Long activeSeconds;
        private Double avgFlowRateLpm;
        private Double peakFlowRateLpm;
    }
}
