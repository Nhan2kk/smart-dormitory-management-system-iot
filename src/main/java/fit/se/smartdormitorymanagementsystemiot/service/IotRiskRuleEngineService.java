package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class IotRiskRuleEngineService {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    @Value("${app.iot.risk.voltage-min-drop:190.0}")
    private double voltageMinDrop;

    @Value("${app.iot.risk.voltage-max-spike:242.0}")
    private double voltageMaxSpike;

    @Value("${app.iot.risk.power-overload-danger:2200.0}")
    private double powerOverloadDanger;

    @Value("${app.iot.risk.power-overload-warning:2000.0}")
    private double powerOverloadWarning;

    @Value("${app.iot.risk.water-flow-leak-threshold:0.2}")
    private double waterFlowLeakThreshold;

    @Value("${app.iot.risk.water-flow-spike-warning:12.0}")
    private double waterFlowSpikeWarning;

    @Value("${app.iot.risk.water-flow-spike-danger:20.0}")
    private double waterFlowSpikeDanger;

    @Value("${app.iot.risk.water-night-leak-hours-start:1}")
    private int nightLeakStart;

    @Value("${app.iot.risk.water-night-leak-hours-end:5}")
    private int nightLeakEnd;

    @Value("${app.iot.risk.water-night-leak-active-minutes:15}")
    private int nightLeakActiveMinutes;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RuleEvaluationResult {
        private double ruleRisk; // 0.0 to 1.0
        private String incidentType; // OVERLOAD, VOLTAGE_DROP, VOLTAGE_SPIKE, LEAK_SUSPECTED, WATER_ABNORMAL_HIGH, null
        private String severity; // INFO, WARNING, DANGER, null
        private List<String> reasons;
        private boolean triggered;
    }

    public RuleEvaluationResult evaluate(HourlyTelemetryDocument telemetry) {
        List<String> reasons = new ArrayList<>();
        double highestRisk = 0.0;
        String triggeredType = null;
        String highestSeverity = "INFO";

        var elec = telemetry.getElectricity();
        var water = telemetry.getWater();

        // 1. Kiểm tra quá tải điện áp & công suất
        if (elec != null) {
            double peakPower = elec.getPeakPowerW() != null ? elec.getPeakPowerW() : 0.0;
            double avgPower = elec.getAvgPowerW() != null ? elec.getAvgPowerW() : 0.0;
            double minVoltage = elec.getMinVoltageV() != null ? elec.getMinVoltageV() : 220.0;
            double avgVoltage = elec.getAvgVoltageV() != null ? elec.getAvgVoltageV() : 220.0;

            if (peakPower >= powerOverloadDanger) {
                highestRisk = Math.max(highestRisk, 1.0);
                triggeredType = "OVERLOAD";
                highestSeverity = "DANGER";
                reasons.add(String.format("Công suất đỉnh vượt ngưỡng nguy hiểm: %.1fW >= %.1fW (Nguy cơ chập cháy/nhảy CB)",
                        peakPower, powerOverloadDanger));
            } else if (peakPower >= powerOverloadWarning) {
                highestRisk = Math.max(highestRisk, 0.75);
                if (triggeredType == null) triggeredType = "OVERLOAD";
                if (!"DANGER".equals(highestSeverity)) highestSeverity = "WARNING";
                reasons.add(String.format("Công suất tiêu thụ cao bất thường: %.1fW >= %.1fW",
                        peakPower, powerOverloadWarning));
            }

            if (minVoltage > 0 && minVoltage < voltageMinDrop) {
                highestRisk = Math.max(highestRisk, 0.70);
                if (triggeredType == null) triggeredType = "VOLTAGE_DROP";
                if (!"DANGER".equals(highestSeverity)) highestSeverity = "WARNING";
                reasons.add(String.format("Sụt áp lưới điện: Điện áp thấp nhất %.1fV < %.1fV",
                        minVoltage, voltageMinDrop));
            } else if (avgVoltage > voltageMaxSpike) {
                highestRisk = Math.max(highestRisk, 0.80);
                if (triggeredType == null) triggeredType = "VOLTAGE_SPIKE";
                if (!"DANGER".equals(highestSeverity)) highestSeverity = "WARNING";
                reasons.add(String.format("Quá áp lưới điện: Điện áp trung bình %.1fV > %.1fV (Nguy cơ hỏng thiết bị)",
                        avgVoltage, voltageMaxSpike));
            }
        }

        // 2. Kiểm tra lưu lượng nước và rò rỉ ban đêm
        if (water != null) {
            double peakFlow = water.getPeakFlowRateLpm() != null ? water.getPeakFlowRateLpm() : 0.0;
            double avgFlow = water.getAvgFlowRateLpm() != null ? water.getAvgFlowRateLpm() : 0.0;
            int activeMinutes = water.getActiveMinutes() != null ? water.getActiveMinutes().intValue() : 0;

            if (peakFlow >= waterFlowSpikeDanger) {
                highestRisk = Math.max(highestRisk, 0.95);
                triggeredType = "WATER_ABNORMAL_HIGH";
                highestSeverity = "DANGER";
                reasons.add(String.format("Lưu lượng nước tăng vọt cực lớn: %.1f L/phút >= %.1f L/phút (Nguy cơ vỡ đường ống)",
                        peakFlow, waterFlowSpikeDanger));
            } else if (peakFlow >= waterFlowSpikeWarning) {
                highestRisk = Math.max(highestRisk, 0.75);
                if (triggeredType == null) triggeredType = "WATER_ABNORMAL_HIGH";
                if (!"DANGER".equals(highestSeverity)) highestSeverity = "WARNING";
                reasons.add(String.format("Lưu lượng nước cao bất thường: %.1f L/phút >= %.1f L/phút",
                        peakFlow, waterFlowSpikeWarning));
            }

            // Phân tích rò rỉ ban đêm (1h - 5h sáng)
            ZonedDateTime zdt = telemetry.getTimestamp() != null
                    ? telemetry.getTimestamp().atZone(VN_ZONE)
                    : ZonedDateTime.now(VN_ZONE);
            int hour = zdt.getHour();

            if (hour >= nightLeakStart && hour <= nightLeakEnd) {
                if (avgFlow >= waterFlowLeakThreshold && activeMinutes >= nightLeakActiveMinutes) {
                    highestRisk = Math.max(highestRisk, 0.85);
                    if (triggeredType == null) triggeredType = "LEAK_SUSPECTED";
                    if (!"DANGER".equals(highestSeverity)) highestSeverity = "WARNING";
                    reasons.add(String.format("Nghi vấn rò rỉ nước ban đêm (%02dh-%02dh): Chảy liên tục %d phút với lưu lượng %.2f L/phút",
                            nightLeakStart, nightLeakEnd, activeMinutes, avgFlow));
                }
            }
        }

        boolean triggered = highestRisk >= 0.70;

        return RuleEvaluationResult.builder()
                .ruleRisk(highestRisk)
                .incidentType(triggeredType)
                .severity(triggered ? highestSeverity : "INFO")
                .reasons(reasons)
                .triggered(triggered)
                .build();
    }
}
