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
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Chấm điểm rủi ro một bản ghi giờ: max(luật, ML điện, ML nước, sức khỏe thiết bị). Điểm từ 0,70 tạo (hoặc gộp
 * vào) cảnh báo trong outbox với {@code eventId} cố định theo giờ/thiết bị/phòng/loại sự cố.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TelemetryRiskEvaluator {
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int HISTORY_HOURS = 168;
    private static final int MAX_ATTEMPTS = 5;
    private static final double ALERT_THRESHOLD = 0.70;
    private static final double DANGER_THRESHOLD = 0.85;
    /** Giờ đo thiếu/dài bất thường hoặc khởi động lại giữa giờ: số liệu không đủ tin cậy cho ML. */
    private static final Set<String> ML_EXCLUDED_FLAGS = Set.of("PARTIAL_INTERVAL", "LONG_INTERVAL", "DEVICE_RESTARTED");

    private final HourlyTelemetryRepository hourlyTelemetryRepository;
    private final AlertDeliveryRepository alertDeliveryRepository;
    private final IotRiskRuleEngineService ruleEngineService;
    private final AiServiceClient aiServiceClient;
    private final MongoTemplate mongoTemplate;

    /** Điểm rủi ro đã tổng hợp của một bản ghi. */
    private record Assessment(
            double ruleRisk, double mlElectricRisk, double mlWaterRisk, double deviceHealthRisk,
            double finalScore, String severity, String incidentType, List<String> reasons, String modelVersion) {}

    public void evaluateTelemetryRisk(HourlyTelemetryDocument telemetry) {
        telemetry = claimForProcessing(telemetry.getId());
        if (telemetry == null) {
            return;
        }
        try {
            log.info("Evaluating risk for telemetry: id={}, roomCode={}", telemetry.getId(), telemetry.getRoomCode());
            Assessment assessment = assess(telemetry);
            HourlyTelemetryDocument.RiskProcessingData riskData = HourlyTelemetryDocument.RiskProcessingData.builder()
                    .status("PROCESSED")
                    .processedAt(Instant.now())
                    .attemptCount(telemetry.getRiskProcessing().getAttemptCount())
                    .ruleRisk(assessment.ruleRisk())
                    .mlElectricRisk(assessment.mlElectricRisk())
                    .mlWaterRisk(assessment.mlWaterRisk())
                    .deviceHealthRisk(assessment.deviceHealthRisk())
                    .finalRiskScore(round3(assessment.finalScore()))
                    .reasons(assessment.reasons())
                    .modelVersion(assessment.modelVersion())
                    .incidentCreated(false)
                    .build();
            if (assessment.finalScore() >= ALERT_THRESHOLD && assessment.incidentType() != null) {
                riskData.setIncidentCreated(true);
                riskData.setIncidentEventId(upsertAlert(telemetry, assessment));
            }
            telemetry.setRiskProcessing(riskData);
            telemetry.setUpdatedAt(Instant.now());
            hourlyTelemetryRepository.save(telemetry);
        } catch (Exception e) {
            log.error("Failed to evaluate risk for telemetry {}: {}", telemetry.getId(), e.getMessage(), e);
            scheduleRetry(telemetry, e);
        }
    }

    private Assessment assess(HourlyTelemetryDocument telemetry) {
        List<HourlyTelemetryDocument> history = hourlyTelemetryRepository
                .findByDeviceIdAndTimestampLessThanOrderByTimestampDesc(
                        telemetry.getDeviceId(), telemetry.getTimestamp(), PageRequest.of(0, HISTORY_HOURS));
        IotRiskRuleEngineService.RuleEvaluationResult rule = ruleEngineService.evaluate(telemetry);
        AiServiceClient.AiPredictionResult ai = predict(telemetry, history);

        double deviceHealthRisk = deviceHealthRisk(telemetry);
        double mlElectricRisk = !ai.isFallback() && ai.getMlElectricRisk() != null ? ai.getMlElectricRisk() : 0.0;
        double mlWaterRisk = !ai.isFallback() && ai.getMlWaterRisk() != null ? ai.getMlWaterRisk() : 0.0;
        double finalScore = Math.max(rule.getRuleRisk(), Math.max(mlElectricRisk, Math.max(mlWaterRisk, deviceHealthRisk)));

        String severity;
        if (rule.isTriggered() && "DANGER".equals(rule.getSeverity())) {
            finalScore = Math.max(finalScore, 0.95);
            severity = "DANGER";
        } else {
            severity = finalScore >= DANGER_THRESHOLD ? "DANGER" : finalScore >= ALERT_THRESHOLD ? "WARNING" : "INFO";
        }

        String incidentType = rule.getIncidentType();
        if (incidentType == null && finalScore >= ALERT_THRESHOLD) {
            incidentType = deviceHealthRisk >= Math.max(mlElectricRisk, mlWaterRisk) ? "SENSOR_ERROR"
                    : mlElectricRisk > mlWaterRisk ? "ELECTRICITY_ABNORMAL_HIGH"
                    : mlWaterRisk > mlElectricRisk ? "WATER_ABNORMAL_HIGH"
                    : "UNKNOWN_ANOMALY";
        }

        List<String> reasons = new ArrayList<>(rule.getReasons());
        if (!ai.isFallback() && ai.getReasons() != null) {
            reasons.addAll(ai.getReasons());
        }
        if (deviceHealthRisk > 0.5) {
            reasons.add("Lỗi phần cứng hoặc cảm biến không phản hồi");
        }
        return new Assessment(rule.getRuleRisk(), mlElectricRisk, mlWaterRisk, deviceHealthRisk,
                finalScore, severity, incidentType, reasons, ai.getModelVersion());
    }

    /** Gọi AI khi biết số cư trú và số liệu đủ tin cậy; không thì chỉ dùng luật (không đoán 4 người). */
    private AiServiceClient.AiPredictionResult predict(
            HourlyTelemetryDocument telemetry, List<HourlyTelemetryDocument> history) {
        boolean occupancyKnown = telemetry.getOccupantsCount() != null && telemetry.getOccupantsCount() >= 0;
        boolean reliable = telemetry.getQualityFlags() == null
                || telemetry.getQualityFlags().stream().noneMatch(ML_EXCLUDED_FLAGS::contains);
        if (occupancyKnown && reliable) {
            return aiServiceClient.predictAnomaly(telemetry, history, telemetry.getOccupantsCount());
        }
        return AiServiceClient.AiPredictionResult.builder()
                .mlElectricRisk(0.0).mlWaterRisk(0.0)
                .modelVersion("rules_only_unknown_occupancy_or_low_quality").isFallback(true).build();
    }

    private static double deviceHealthRisk(HourlyTelemetryDocument telemetry) {
        if (Boolean.FALSE.equals(telemetry.getSensorReadOk())) return 0.85;
        if (telemetry.getRssi() != null && telemetry.getRssi() < -85) return 0.40;
        return 0.0;
    }

    /** Tạo cảnh báo mới hoặc gộp bản ghi này vào cảnh báo cùng giờ đã có; trả về {@code eventId}. */
    private String upsertAlert(HourlyTelemetryDocument telemetry, Assessment assessment) {
        String eventId = String.format("EVT-%s-%s-%s-%s",
                hourBucket(telemetry), telemetry.getDeviceId(), telemetry.getRoomCode().toUpperCase(),
                assessment.incidentType());
        var existing = alertDeliveryRepository.findByEventId(eventId);
        if (existing.isPresent()) {
            AlertDeliveryDocument alert = existing.get();
            if (!alert.getDetection().getReadingIds().contains(telemetry.getId())) {
                alert.getDetection().getReadingIds().add(telemetry.getId());
            }
            alert.setUpdatedAt(Instant.now());
            alertDeliveryRepository.save(alert);
            log.info("Updated existing alert delivery: eventId={}", eventId);
            return eventId;
        }

        AlertDeliveryDocument.DetectionData detection = AlertDeliveryDocument.DetectionData.builder()
                .type(assessment.incidentType())
                .severity(assessment.severity())
                .riskScore(round3(assessment.finalScore()))
                .ruleRisk(assessment.ruleRisk())
                .mlElectricRisk(assessment.mlElectricRisk())
                .mlWaterRisk(assessment.mlWaterRisk())
                .detectedAt(telemetry.getTimestamp() != null ? telemetry.getTimestamp() : Instant.now())
                .readingIds(new ArrayList<>(List.of(telemetry.getId())))
                .reasons(assessment.reasons())
                .modelVersion(assessment.modelVersion())
                .build();
        alertDeliveryRepository.save(AlertDeliveryDocument.pending(
                eventId, telemetry.getDeviceId(), telemetry.getRoomCode(), telemetry.getDataSource(), detection));
        log.info("Created atomic alert delivery document: eventId={}, type={}, score={}",
                eventId, assessment.incidentType(), assessment.finalScore());
        return eventId;
    }

    private static String hourBucket(HourlyTelemetryDocument telemetry) {
        if (telemetry.getHourKey() != null) {
            return telemetry.getHourKey().replace("-", "").replace("T", "");
        }
        ZonedDateTime time = telemetry.getTimestamp() != null
                ? telemetry.getTimestamp().atZone(VN_ZONE) : ZonedDateTime.now(VN_ZONE);
        return time.format(DATE_FORMATTER);
    }

    /** Lỗi khi chấm: thử lại với độ trễ tăng dần (30s, 60s, ...), quá {@value #MAX_ATTEMPTS} lần thì FAILED. */
    private void scheduleRetry(HourlyTelemetryDocument telemetry, Exception error) {
        var processing = telemetry.getRiskProcessing();
        if (processing == null) {
            return;
        }
        int attempts = processing.getAttemptCount() != null ? processing.getAttemptCount() : 1;
        processing.setAttemptCount(attempts);
        processing.setErrorMessage(error.getMessage());
        if (attempts < MAX_ATTEMPTS) {
            long delaySeconds = (long) Math.pow(2, attempts) * 15;
            processing.setStatus("RETRY");
            processing.setNextAttemptAt(Instant.now().plusSeconds(delaySeconds));
            log.info("Telemetry {} scheduled for retry in {} seconds (attempt {})", telemetry.getId(), delaySeconds, attempts);
        } else {
            processing.setStatus("FAILED");
            log.error("Telemetry {} permanently FAILED after {} attempts", telemetry.getId(), attempts);
        }
        telemetry.setUpdatedAt(Instant.now());
        hourlyTelemetryRepository.save(telemetry);
    }

    /**
     * Nhận bản ghi để chấm (PENDING/RETRY, hoặc PROCESSING bị treo quá 5 phút) bằng một lệnh cập nhật nguyên tử,
     * để nhiều worker không chấm trùng. Trả về {@code null} nếu bản ghi đã được worker khác nhận.
     */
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
                Criteria.where("riskProcessing.attemptCount").lt(MAX_ATTEMPTS),
                available));
        Update update = new Update()
                .set("riskProcessing.status", "PROCESSING")
                .set("riskProcessing.lockedAt", now)
                .set("riskProcessing.lockedBy", UUID.randomUUID().toString())
                .inc("riskProcessing.attemptCount", 1)
                .set("updatedAt", now);
        return mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), HourlyTelemetryDocument.class);
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
