package fit.se.smartdormitorymanagementsystemiot.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class AiServiceClient {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String aiBaseUrl;
    private final String serviceToken;
    private final long timeoutMs;

    public AiServiceClient(
            @org.springframework.beans.factory.annotation.Autowired(required = false) ObjectMapper objectMapper,
            @Value("${app.ai.base-url:http://localhost:8000/api/sdms/v1}") String aiBaseUrl,
            @Value("${app.ai.service-token:}") String serviceToken,
            @Value("${app.ai.timeout-ms:2000}") long timeoutMs) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.aiBaseUrl = aiBaseUrl.replaceAll("/+$", "");
        this.serviceToken = serviceToken;
        this.timeoutMs = timeoutMs;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiPredictionResult {
        private Double mlElectricRisk;
        private Double mlWaterRisk;
        private Double mlRiskScore;
        private List<String> reasons;
        private String modelVersion;
        private boolean isFallback;
    }

    public AiPredictionResult predictAnomaly(
            HourlyTelemetryDocument current,
            List<HourlyTelemetryDocument> history,
            int occupantsCount) {

        String targetUrl = aiBaseUrl + "/anomaly/predict";
        try {
            Map<String, Object> requestPayload = buildRequestPayload(current, history, occupantsCount);
            String bodyJson = objectMapper.writeValueAsString(requestPayload);

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(targetUrl))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson));
            if (serviceToken != null && !serviceToken.isBlank()) {
                requestBuilder.header("X-Service-Token", serviceToken);
            }
            HttpRequest request = requestBuilder.build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                return objectMapper.readValue(response.body(), AiPredictionResult.class);
            } else {
                log.warn("AI Service returned HTTP {}: {}, applying fallback", response.statusCode(), response.body());
                return buildFallback("AI service returned HTTP " + response.statusCode());
            }
        } catch (Exception e) {
            log.warn("Failed to contact AI service at {} ({}). Applying rule fallback.", targetUrl, e.getMessage());
            return buildFallback(e.getMessage());
        }
    }

    private Map<String, Object> buildRequestPayload(
            HourlyTelemetryDocument current,
            List<HourlyTelemetryDocument> history,
            int occupantsCount) {

        ZonedDateTime zdt = current.getTimestamp() != null
                ? current.getTimestamp().atZone(VN_ZONE)
                : ZonedDateTime.now(VN_ZONE);

        Map<String, Object> reading = new LinkedHashMap<>();
        var elec = current.getElectricity();
        var water = current.getWater();

        reading.put("consumptionKwh", elec != null && elec.getConsumptionKwh() != null ? elec.getConsumptionKwh() : 0.0);
        reading.put("peakPowerW", elec != null && elec.getPeakPowerW() != null ? elec.getPeakPowerW() : 0.0);
        reading.put("avgPowerW", elec != null && elec.getAvgPowerW() != null ? elec.getAvgPowerW() : 0.0);
        reading.put("minVoltageV", elec != null && elec.getMinVoltageV() != null ? elec.getMinVoltageV() : 220.0);
        reading.put("avgVoltageV", elec != null && elec.getAvgVoltageV() != null ? elec.getAvgVoltageV() : 220.0);
        reading.put("maxCurrentA", elec != null && elec.getMaxCurrentA() != null ? elec.getMaxCurrentA() : 0.0);

        reading.put("consumptionM3", water != null && water.getConsumptionM3() != null ? water.getConsumptionM3() : 0.0);
        reading.put("consumptionLiters", water != null && water.getConsumptionLiters() != null ? water.getConsumptionLiters() : 0.0);
        reading.put("activeMinutes", water != null && water.getActiveMinutes() != null ? water.getActiveMinutes() : 0);
        reading.put("avgFlowRateLpm", water != null && water.getAvgFlowRateLpm() != null ? water.getAvgFlowRateLpm() : 0.0);
        reading.put("peakFlowRateLpm", water != null && water.getPeakFlowRateLpm() != null ? water.getPeakFlowRateLpm() : 0.0);

        reading.put("hourOfDay", zdt.getHour());
        reading.put("dayOfWeek", zdt.getDayOfWeek().getValue());
        reading.put("isWeekend", zdt.getDayOfWeek().getValue() >= 6);
        reading.put("timestamp", current.getTimestamp() != null ? current.getTimestamp().toString() : null);

        List<Map<String, Object>> historyList = new ArrayList<>();
        if (history != null) {
            for (HourlyTelemetryDocument doc : history) {
                Map<String, Object> item = new LinkedHashMap<>();
                var hElec = doc.getElectricity();
                var hWater = doc.getWater();
                item.put("timestamp", doc.getTimestamp() != null ? doc.getTimestamp().toString() : null);
                item.put("consumptionKwh", hElec != null && hElec.getConsumptionKwh() != null ? hElec.getConsumptionKwh() : 0.0);
                item.put("peakPowerW", hElec != null && hElec.getPeakPowerW() != null ? hElec.getPeakPowerW() : 0.0);
                item.put("consumptionLiters", hWater != null && hWater.getConsumptionLiters() != null ? hWater.getConsumptionLiters() : 0.0);
                item.put("avgFlowRateLpm", hWater != null && hWater.getAvgFlowRateLpm() != null ? hWater.getAvgFlowRateLpm() : 0.0);
                historyList.add(item);
            }
        }

        Map<String, Object> masterContext = new LinkedHashMap<>();
        masterContext.put("roomCode", current.getRoomCode());
        masterContext.put("occupantsCount", occupantsCount);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("reading", reading);
        root.put("history", historyList);
        root.put("masterContext", masterContext);
        return root;
    }

    private AiPredictionResult buildFallback(String reason) {
        return AiPredictionResult.builder()
                .mlElectricRisk(0.0)
                .mlWaterRisk(0.0)
                .mlRiskScore(0.0)
                .reasons(Collections.emptyList())
                .modelVersion("fallback_rules_only")
                .isFallback(true)
                .build();
    }
}
