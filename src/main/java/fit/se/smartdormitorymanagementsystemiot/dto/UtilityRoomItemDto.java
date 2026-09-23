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
    private double startWaterM3;
    private double endWaterM3;
    private double waterM3;
    private double electricityCost;
    private double waterCost;
    private double totalCost;
    private String status; // "normal", "high", "anomaly"
    private boolean hasAnomaly;
    private String anomalyDescription;
    private Instant lastReportedAt;
}
