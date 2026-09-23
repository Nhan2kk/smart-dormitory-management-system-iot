package fit.se.smartdormitorymanagementsystemiot.dto;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UtilityAnalyticsDto {
    private List<MonthlyTrendPoint> trends;
    private List<BuildingUsagePoint> byBuilding;
    private List<TopRoomUsagePoint> topRooms;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MonthlyTrendPoint {
        private int month;
        private double electricityKwh;
        private double waterM3;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BuildingUsagePoint {
        private String building;
        private double electricityKwh;
        private double waterM3;
        private double percentage;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TopRoomUsagePoint {
        private String roomCode;
        private String buildingCode;
        private double electricityKwh;
        private double waterM3;
    }
}
