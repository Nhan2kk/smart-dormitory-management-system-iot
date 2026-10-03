package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument;
import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import fit.se.smartdormitorymanagementsystemiot.repository.AlertDeliveryRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class TelemetryRiskEvaluator {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final HourlyTelemetryRepository hourlyTelemetryRepository;
    private final AlertDeliveryRepository alertDeliveryRepository;
    private final IotRiskRuleEngineService ruleEngineService;
    private final AiServiceClient aiServiceClient;
    private final MongoTemplate mongoTemplate;

    @Value("${app.iot.risk.ml-alerts-enabled:false}")
    private boolean mlAlertsEnabled;

    /** Chấm ML shadow cho dữ liệu SIMULATED để so sánh với luật; cảnh báo chỉ-ML vẫn chỉ dành cho REAL. */
    @Value("${app.iot.risk.ml-on-simulated:true}")
    private boolean mlOnSimulated;

    public void evaluateTelemetryRisk(HourlyTelemetryDocument telemetry) {
        telemetry = claimForProcessing(telemetry.getId());
        if (telemetry == null) {
            return;
        }
        try {
            log.info("Evaluating risk for telemetry: id={}, roomCode={}", telemetry.getId(), telemetry.getRoomCode());

            // 1. Fetch historical readings (up to 168 hours / 7 days)
            List<HourlyTelemetryDocument> pastHistory = hourlyTelemetryRepository
                    .findByDeviceIdAndTimestampLessThanOrderByTimestampDesc(
                            telemetry.getDeviceId(), telemetry.getTimestamp(), PageRequest.of(0, 168));

            // 2. Rule-based evaluation
            IotRiskRuleEngineService.RuleEvaluationResult ruleResult = ruleEngineService.evaluate(telemetry);

            // 3. AI ML-based evaluation; số cư trú không rõ thì không chấm ML thay vì đoán 4 người.
            boolean occupancyKnown = telemetry.getOccupantsCount() != null && telemetry.getOccupantsCount() >= 0;
            int occupants = occupancyKnown ? telemetry.getOccupantsCount() : 0;
            boolean isReal = "REAL".equalsIgnoreCase(telemetry.getDataSource());
            boolean mlApplicable = occupancyKnown
                    && (isReal || mlOnSimulated)
                    && (telemetry.getQualityFlags() == null
                            || (!telemetry.getQualityFlags().contains("PARTIAL_INTERVAL")
                                    && !telemetry.getQualityFlags().contains("LONG_INTERVAL")));
            AiServiceClient.AiPredictionResult aiResult = mlApplicable
                    ? aiServiceClient.predictAnomaly(telemetry, pastHistory, occupants)
                    : AiServiceClient.AiPredictionResult.builder()
                            .mlElectricRisk(0.0).mlWaterRisk(0.0)
                            .modelVersion("rules_only_unknown_occupancy_or_low_quality").isFallback(true).build();

            // 4. Device health risk
            double deviceHealthRisk = 0.0;
            if (Boolean.FALSE.equals(telemetry.getSensorReadOk())) {
                deviceHealthRisk = 0.85;
            } else if (telemetry.getRssi() != null && telemetry.getRssi() < -85) {
                deviceHealthRisk = 0.40;
            }

            // 5. Compute hybrid risk score according to Plan:
            // finalRisk = max(ruleRisk, mlElectricRisk, mlWaterRisk, deviceHealthRisk)
            double ruleRisk = ruleResult.getRuleRisk();
            double mlElecRisk = !aiResult.isFallback() && aiResult.getMlElectricRisk() != null
                    ? aiResult.getMlElectricRisk() : 0.0;
            double mlWaterRisk = !aiResult.isFallback() && aiResult.getMlWaterRisk() != null
                    ? aiResult.getMlWaterRisk() : 0.0;

            double finalScore = Math.max(ruleRisk, Math.max(mlElecRisk, Math.max(mlWaterRisk, deviceHealthRisk)));
            String incidentType = ruleResult.getIncidentType();
            String severity = ruleResult.getSeverity();

            if (ruleResult.isTriggered() && "DANGER".equals(ruleResult.getSeverity())) {
                finalScore = Math.max(finalScore, 0.95);
                severity = "DANGER";
            } else {
                if (finalScore >= 0.85) {
                    severity = "DANGER";
                } else if (finalScore >= 0.70) {
                    severity = "WARNING";
                } else {
                    severity = "INFO";
                }
            }

            // Determine incident type if not set by rule
            if (incidentType == null && finalScore >= 0.70) {
                if (deviceHealthRisk >= Math.max(mlElecRisk, mlWaterRisk)) {
                    incidentType = "SENSOR_ERROR";
                } else if (mlElecRisk > mlWaterRisk) {
                    incidentType = "ELECTRICITY_ABNORMAL_HIGH";
                } else if (mlWaterRisk > mlElecRisk) {
                    incidentType = "WATER_ABNORMAL_HIGH";
                } else {
                    incidentType = "UNKNOWN_ANOMALY";
                }
            }

            // Combine reasons
            List<String> combinedReasons = new ArrayList<>(ruleResult.getReasons());
            if (!aiResult.isFallback() && aiResult.getReasons() != null && !aiResult.getReasons().isEmpty()) {
                combinedReasons.addAll(aiResult.getReasons());
            }
            if (deviceHealthRisk > 0.5) {
                combinedReasons.add("Lỗi phần cứng hoặc cảm biến không phản hồi");
            }
            boolean mlOnlyDetection = ruleRisk < 0.70 && deviceHealthRisk < 0.70
                    && Math.max(mlElecRisk, mlWaterRisk) >= 0.70;
            boolean mlAlertsAllowed = mlAlertsEnabled && isReal;
            if (mlOnlyDetection && !mlAlertsAllowed) {
                combinedReasons.add("ML đang ở shadow mode; chưa phát cảnh báo chỉ dựa trên mô hình");
            }

            // Update telemetry riskProcessing
            HourlyTelemetryDocument.RiskProcessingData riskData = HourlyTelemetryDocument.RiskProcessingData.builder()
                    .status("PROCESSED")
                    .processedAt(Instant.now())
                    .attemptCount(telemetry.getRiskProcessing().getAttemptCount())
                    .ruleRisk(ruleRisk)
                    .mlElectricRisk(mlElecRisk)
                    .mlWaterRisk(mlWaterRisk)
                    .deviceHealthRisk(deviceHealthRisk)
                    .finalRiskScore(Math.round(finalScore * 1000.0) / 1000.0)
                    .reasons(combinedReasons)
                    .modelVersion(aiResult.getModelVersion())
                    .incidentCreated(false)
                    .build();

            // 6. If risk >= 0.70, generate or update incident alert delivery document with deterministic eventId
            if (finalScore >= 0.70 && incidentType != null
                    && (!mlOnlyDetection || mlAlertsAllowed)) {
                ZonedDateTime zdt = telemetry.getTimestamp() != null
                        ? telemetry.getTimestamp().atZone(VN_ZONE)
                        : ZonedDateTime.now(VN_ZONE);
                String dateStr = zdt.format(DATE_FORMATTER);
                String hourBucket = telemetry.getHourKey() != null
                        ? telemetry.getHourKey().replace("-", "").replace("T", "")
                        : dateStr;

                // Deterministic eventId: EVT-<hourBucket>-<deviceId>-<roomCode>-<incidentType>
                String eventId = String.format("EVT-%s-%s-%s-%s",
                        hourBucket,
                        telemetry.getDeviceId(),
                        telemetry.getRoomCode().toUpperCase(),
                        incidentType);

                Optional<AlertDeliveryDocument> existingAlert = alertDeliveryRepository.findByEventId(eventId);
                if (existingAlert.isPresent()) {
                    AlertDeliveryDocument alertDoc = existingAlert.get();
                    if (!alertDoc.getDetection().getReadingIds().contains(telemetry.getId())) {
                        alertDoc.getDetection().getReadingIds().add(telemetry.getId());
                    }
                    alertDoc.setUpdatedAt(Instant.now());
                    alertDeliveryRepository.save(alertDoc);
                    log.info("Updated existing alert delivery: eventId={}", eventId);
                } else {
                    AlertDeliveryDocument alertDoc = AlertDeliveryDocument.builder()
                            .id(eventId)
                            .eventId(eventId)
                            .deviceId(telemetry.getDeviceId())
                            .roomCode(telemetry.getRoomCode())
                            .dataSource(telemetry.getDataSource())
                            .detection(AlertDeliveryDocument.DetectionData.builder()
                                    .type(incidentType)
                                    .severity(severity)
                                    .riskScore(Math.round(finalScore * 1000.0) / 1000.0)
                                    .ruleRisk(ruleRisk)
                                    .mlElectricRisk(mlElecRisk)
                                    .mlWaterRisk(mlWaterRisk)
                                    .detectedAt(telemetry.getTimestamp() != null ? telemetry.getTimestamp() : Instant.now())
                                    .readingIds(new ArrayList<>(Collections.singletonList(telemetry.getId())))
                                    .reasons(combinedReasons)
                                    .modelVersion(aiResult.getModelVersion())
                                    .build())
                            .delivery(AlertDeliveryDocument.DeliveryData.builder()
                                    .status("PENDING")
                                    .attemptCount(0)
                                    .nextAttemptAt(Instant.now())
                                    .build())
                            .createdAt(Instant.now())
                            .updatedAt(Instant.now())
                            .build();

                    alertDeliveryRepository.save(alertDoc);
                    log.info("Created atomic alert delivery document: eventId={}, type={}, score={}",
                            eventId, incidentType, finalScore);
                }

                riskData.setIncidentCreated(true);
                riskData.setIncidentEventId(eventId);
            }

            telemetry.setRiskProcessing(riskData);
            telemetry.setUpdatedAt(Instant.now());
            hourlyTelemetryRepository.save(telemetry);

        } catch (Exception e) {
            log.error("Failed to evaluate risk for telemetry {}: {}", telemetry.getId(), e.getMessage(), e);
            if (telemetry.getRiskProcessing() != null) {
                int attempts = telemetry.getRiskProcessing().getAttemptCount() != null
                        ? telemetry.getRiskProcessing().getAttemptCount()
                        : 1;
                telemetry.getRiskProcessing().setAttemptCount(attempts);
                telemetry.getRiskProcessing().setErrorMessage(e.getMessage());
                if (attempts < 5) {
                    telemetry.getRiskProcessing().setStatus("RETRY");
                    telemetry.getRiskProcessing().setNextAttemptAt(Instant.now().plusSeconds((long) Math.pow(2, attempts) * 15));
                    log.info("Telemetry {} scheduled for retry in {} seconds (attempt {})",
                            telemetry.getId(), (long) Math.pow(2, attempts) * 15, attempts);
                } else {
                    telemetry.getRiskProcessing().setStatus("FAILED");
                    log.error("Telemetry {} permanently FAILED after {} attempts", telemetry.getId(), attempts);
                }
                telemetry.setUpdatedAt(Instant.now());
                hourlyTelemetryRepository.save(telemetry);
            }
        }
    }

    private HourlyTelemetryDocument claimForProcessing(String telemetryId) {
        if (telemetryId == null || telemetryId.isBlank()) {
            return null;
        }
        Instant now = Instant.now();
        Criteria available = new Criteria().orOperator(
                Criteria.where("riskProcessing.status").in("PENDING", "RETRY"),
                Criteria.where("riskProcessing.status").is("PROCESSING")
                        .and("riskProcessing.lockedAt").lte(now.minusSeconds(300)));
        Query query = Query.query(new Criteria().andOperator(
                Criteria.where("_id").is(telemetryId),
                Criteria.where("riskProcessing.attemptCount").lt(5),
                available));
        Update update = new Update()
                .set("riskProcessing.status", "PROCESSING")
                .set("riskProcessing.lockedAt", now)
                .set("riskProcessing.lockedBy", UUID.randomUUID().toString())
                .inc("riskProcessing.attemptCount", 1)
                .set("updatedAt", now);
        return mongoTemplate.findAndModify(
                query,
                update,
                FindAndModifyOptions.options().returnNew(true),
                HourlyTelemetryDocument.class);
    }
}
