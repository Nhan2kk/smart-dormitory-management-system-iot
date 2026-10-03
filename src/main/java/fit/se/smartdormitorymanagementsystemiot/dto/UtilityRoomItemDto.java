package fit.se.smartdormitorymanagementsystemiot.dto;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UtilityRoomItemDto {
    private String id;
    private String roomCode;
    private String buildingCode;
    private int floor;
    private int occupantsCount;
    private double startElectricityKwh;
    private double endElectricityKwh;
    private double electricityKwh;
    private boolean hasElectricityData;
    private double startWaterM3;
    private double endWaterM3;
    private double waterM3;
    private boolean hasWaterData;
    private Double electricityCost;
    private Double waterCost;
    private Double totalCost;
    private String status; // "normal", "high", "anomaly"
    private boolean hasAnomaly;
    private String anomalyDescription;
    private Instant lastReportedAt;
}
