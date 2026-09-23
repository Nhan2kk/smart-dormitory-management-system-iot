package fit.se.smartdormitorymanagementsystemiot.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UtilitySummaryDto {
    private double totalElectricityKwh;
    private double totalWaterM3;
    private double totalCost;
    private int occupiedRooms;
    private int totalRooms;
    private int anomalyRoomsCount;
    private int activeDevicesCount;
}
