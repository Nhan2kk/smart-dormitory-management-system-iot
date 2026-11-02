package fit.se.smartdormitorymanagementsystemiot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument;
import fit.se.smartdormitorymanagementsystemiot.repository.AlertDeliveryRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class OutboxWorker {

    private final AlertDeliveryRepository alertDeliveryRepository;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String serverBaseUrl;
    private final String serviceToken;
    private final int maxRetries;

    public OutboxWorker(
            AlertDeliveryRepository alertDeliveryRepository,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Value("${app.server.base-url:http://localhost:8080/api/sdms/v1}") String serverBaseUrl,
            @Value("${app.server.service-token}") String serviceToken,
            @Value("${app.iot.outbox.max-retries:5}") int maxRetries) {
        this.alertDeliveryRepository = alertDeliveryRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.serverBaseUrl = serverBaseUrl.replaceAll("/+$", "");
        this.serviceToken = serviceToken;
        this.maxRetries = maxRetries;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Scheduled(fixedDelayString = "${app.iot.outbox.poll-ms:5000}")
    public void processPendingDeliveries() {
        List<AlertDeliveryDocument> pendingList = alertDeliveryRepository
                .findPendingDeliveries(Instant.now(), PageRequest.of(0, 50));

        if (pendingList.isEmpty()) {
            return;
        }

        log.info("Found {} pending alert deliveries to dispatch to backend server", pendingList.size());

        for (AlertDeliveryDocument doc : pendingList) {
            dispatchAlert(doc);
        }
    }

    private void dispatchAlert(AlertDeliveryDocument doc) {
        String targetUrl = serverBaseUrl + "/internal/iot/incidents";
        try {
            Map<String, Object> payload = buildIngestPayload(doc);
            String jsonBody = objectMapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder(URI.create(targetUrl))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Service-Token", serviceToken)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            int statusCode = response.statusCode();
            if (statusCode == 200 || statusCode == 201) {
                doc.getDelivery().setStatus("SENT");
                doc.getDelivery().setDeliveredAt(Instant.now());
                doc.getDelivery().setLastAttemptAt(Instant.now());
                doc.getDelivery().setLastError(null);
                doc.setUpdatedAt(Instant.now());
                alertDeliveryRepository.save(doc);
                log.info("Successfully delivered alert {} to server", doc.getEventId());
            } else {
                handleDeliveryFailure(doc, "Server responded with status " + statusCode + ": " + response.body());
            }
        } catch (Exception e) {
            handleDeliveryFailure(doc, "Connection error: " + e.getMessage());
        }
    }

    private void handleDeliveryFailure(AlertDeliveryDocument doc, String errorMessage) {
        log.warn("Delivery failure for alert {}: {}", doc.getEventId(), errorMessage);
        int attempts = doc.getDelivery().getAttemptCount() + 1;
        doc.getDelivery().setAttemptCount(attempts);
        doc.getDelivery().setLastAttemptAt(Instant.now());
        doc.getDelivery().setLastError(errorMessage);

        if (attempts >= maxRetries) {
            doc.getDelivery().setStatus("FAILED");
            log.error("Alert {} permanently FAILED after {} attempts", doc.getEventId(), attempts);
        } else {
            doc.getDelivery().setStatus("RETRY");
            long backoffSeconds = (long) Math.pow(2, Math.min(attempts, 6)) * 5;
            doc.getDelivery().setNextAttemptAt(Instant.now().plusSeconds(backoffSeconds));
            log.info("Scheduled retry for alert {} in {} seconds (attempt {})",
                    doc.getEventId(), backoffSeconds, attempts);
        }
        doc.setUpdatedAt(Instant.now());
        alertDeliveryRepository.save(doc);
    }

    private Map<String, Object> buildIngestPayload(AlertDeliveryDocument doc) {
        var detection = doc.getDetection();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("eventId", doc.getEventId());
        map.put("deviceId", doc.getDeviceId());
        map.put("roomCode", doc.getRoomCode());
        map.put("dataSource", doc.getDataSource());
        map.put("type", detection.getType());
        map.put("severity", detection.getSeverity());
        map.put("riskScore", detection.getRiskScore());
        map.put("ruleRisk", detection.getRuleRisk());
        map.put("mlElectricRisk", detection.getMlElectricRisk());
        map.put("mlWaterRisk", detection.getMlWaterRisk());
        map.put("detectedAt", detection.getDetectedAt() != null ? detection.getDetectedAt().toString() : null);
        map.put("readingIds", detection.getReadingIds());
        map.put("reasons", detection.getReasons());
        map.put("modelVersion", detection.getModelVersion());
        return map;
    }
}
