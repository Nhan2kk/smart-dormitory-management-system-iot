package fit.se.smartdormitorymanagementsystemiot.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AnomalyMeta {
    private String status; // NORMAL, OVERLOAD, VOLTAGE_DROP, LEAK_SUSPECTED, ABNORMAL_HIGH, ZERO_CONSUMPTION
    private double riskScore; // 0.0 - 1.0
    private String note;
}
