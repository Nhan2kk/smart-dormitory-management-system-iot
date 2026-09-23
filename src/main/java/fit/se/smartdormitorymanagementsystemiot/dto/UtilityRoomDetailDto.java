package fit.se.smartdormitorymanagementsystemiot.dto;

import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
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
public class UtilityRoomDetailDto {
    private String roomCode;
    private String buildingCode;
    private int floor;
    private int occupantsCount;
    private Instant lastReportedAt;

    // Real-time snapshot
    private double currentVoltageV;
    private double currentCurrentA;
    private double currentPowerW;
    private double currentFlowRateLpm;
    private double currentEnergyKwh;
    private double currentTotalLiters;

    // Anomaly & Risks
    private boolean hasAnomaly;
    private List<String> anomalyDescriptions;

    // 24-hour reading series
    private List<ElectricityHourlyReading> electricityHourly;
    private List<WaterHourlyReading> waterHourly;
}
