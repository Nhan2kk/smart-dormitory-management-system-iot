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
public class UtilityUsageSeriesDto {
    private String unit;
    private List<Point> points;

    /** {@code bucket}: {@code YYYY-MM-DD} (DAY) hoặc {@code YYYY-MM-DDTHH} (HOUR), giờ Việt Nam. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Point {
        private String bucket;
        private double electricityKwh;
        private double waterM3;
    }
}
