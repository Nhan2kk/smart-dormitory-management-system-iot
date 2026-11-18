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

    /**
     * Kết quả gom dần trong một lần đánh giá. Mức DANGER ghi đè loại sự cố; mức WARNING chỉ đặt loại sự cố khi
     * chưa có và không hạ mức DANGER đã ghi nhận.
     */
    private static final class Findings {
        private final List<String> reasons = new ArrayList<>();
        private double risk;
        private String type;
        private String severity = "INFO";

        void danger(double ruleRisk, String incidentType, String reason) {
            risk = Math.max(risk, ruleRisk);
            type = incidentType;
            severity = "DANGER";
            reasons.add(reason);
        }

        void warning(double ruleRisk, String incidentType, String reason) {
            risk = Math.max(risk, ruleRisk);
            if (type == null) type = incidentType;
            if (!"DANGER".equals(severity)) severity = "WARNING";
            reasons.add(reason);
        }

        RuleEvaluationResult toResult() {
            boolean triggered = risk >= 0.70;
            return RuleEvaluationResult.builder()
                    .ruleRisk(risk)
                    .incidentType(type)
                    .severity(triggered ? severity : "INFO")
                    .reasons(reasons)
                    .triggered(triggered)
                    .build();
        }
    }

    public RuleEvaluationResult evaluate(HourlyTelemetryDocument telemetry) {
        Findings findings = new Findings();
        if (telemetry.getElectricity() != null) {
            checkElectricity(telemetry.getElectricity(), findings);
        }
        if (telemetry.getWater() != null) {
            checkWater(telemetry, findings);
        }
        return findings.toResult();
    }

    /** Quá tải công suất và bất thường điện áp lưới. */
    private void checkElectricity(HourlyTelemetryDocument.ElectricityReadingData elec, Findings findings) {
        double peakPower = valueOr(elec.getPeakPowerW(), 0.0);
        double minVoltage = valueOr(elec.getMinVoltageV(), 220.0);
        double avgVoltage = valueOr(elec.getAvgVoltageV(), 220.0);

        if (peakPower >= powerOverloadDanger) {
            findings.danger(1.0, "OVERLOAD", String.format(
                    "Công suất đỉnh vượt ngưỡng nguy hiểm: %.1fW >= %.1fW (Nguy cơ chập cháy/nhảy CB)",
                    peakPower, powerOverloadDanger));
        } else if (peakPower >= powerOverloadWarning) {
            findings.warning(0.75, "OVERLOAD", String.format(
                    "Công suất tiêu thụ cao bất thường: %.1fW >= %.1fW", peakPower, powerOverloadWarning));
        }

        if (minVoltage > 0 && minVoltage < voltageMinDrop) {
            findings.warning(0.75, "VOLTAGE_DROP", String.format(
                    "Sụt áp lưới điện: Điện áp thấp nhất %.1fV < %.1fV", minVoltage, voltageMinDrop));
        } else if (avgVoltage > voltageMaxSpike) {
            findings.warning(0.80, "VOLTAGE_SPIKE", String.format(
                    "Quá áp lưới điện: Điện áp trung bình %.1fV > %.1fV (Nguy cơ hỏng thiết bị)",
                    avgVoltage, voltageMaxSpike));
        }
    }

    /** Lưu lượng nước tăng vọt và nước chảy liên tục ban đêm (nghi rò rỉ). */
    private void checkWater(HourlyTelemetryDocument telemetry, Findings findings) {
        var water = telemetry.getWater();
        double peakFlow = valueOr(water.getPeakFlowRateLpm(), 0.0);
        double avgFlow = valueOr(water.getAvgFlowRateLpm(), 0.0);
        int activeMinutes = water.getActiveMinutes() != null ? water.getActiveMinutes().intValue() : 0;

        if (peakFlow >= waterFlowSpikeDanger) {
            findings.danger(0.95, "WATER_ABNORMAL_HIGH", String.format(
                    "Lưu lượng nước tăng vọt cực lớn: %.1f L/phút >= %.1f L/phút (Nguy cơ vỡ đường ống)",
                    peakFlow, waterFlowSpikeDanger));
        } else if (peakFlow >= waterFlowSpikeWarning) {
            findings.warning(0.75, "WATER_ABNORMAL_HIGH", String.format(
                    "Lưu lượng nước cao bất thường: %.1f L/phút >= %.1f L/phút", peakFlow, waterFlowSpikeWarning));
        }

        int hour = (telemetry.getTimestamp() != null
                ? telemetry.getTimestamp().atZone(VN_ZONE) : ZonedDateTime.now(VN_ZONE)).getHour();
        boolean night = hour >= nightLeakStart && hour <= nightLeakEnd;
        if (night && avgFlow >= waterFlowLeakThreshold && activeMinutes >= nightLeakActiveMinutes) {
            findings.warning(0.85, "LEAK_SUSPECTED", String.format(
                    "Nghi vấn rò rỉ nước ban đêm (%02dh-%02dh): Chảy liên tục %d phút với lưu lượng %.2f L/phút",
                    nightLeakStart, nightLeakEnd, activeMinutes, avgFlow));
        }
    }

    private static double valueOr(Double value, double fallback) {
        return value != null ? value : fallback;
    }
}
