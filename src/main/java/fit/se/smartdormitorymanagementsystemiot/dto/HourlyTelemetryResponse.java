package fit.se.smartdormitorymanagementsystemiot.dto;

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
public class HourlyTelemetryResponse {
    private String status;
    private String message;
    private String electricityReadingId;
    private String waterReadingId;
    private List<String> detectedAnomalies;
    private Instant processedAt;
}
