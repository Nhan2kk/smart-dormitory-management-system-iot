package fit.se.smartdormitorymanagementsystemiot.controller;

import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryResponse;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.service.TelemetryService;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/iot/telemetry")
public class TelemetryController {

    private final TelemetryService telemetryService;
    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;
    private final fit.se.smartdormitorymanagementsystemiot.repository.AlertDeliveryRepository alertDeliveryRepository;
    private final String expectedDeviceKey;

    public TelemetryController(
            TelemetryService telemetryService,
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            fit.se.smartdormitorymanagementsystemiot.repository.AlertDeliveryRepository alertDeliveryRepository,
            @org.springframework.beans.factory.annotation.Value("${app.iot.device-key}") String expectedDeviceKey) {
        this.telemetryService = telemetryService;
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.alertDeliveryRepository = alertDeliveryRepository;
        this.expectedDeviceKey = expectedDeviceKey;
    }

    @PostMapping("/hourly")
    @SecurityRequirement(name = "deviceKey")
    public ResponseEntity<HourlyTelemetryResponse> receiveHourlyTelemetry(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @Valid @RequestBody HourlyTelemetryRequest request) {

        if (deviceKey == null || !deviceKey.equals(expectedDeviceKey)) {
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNAUTHORIZED)
                    .body(HourlyTelemetryResponse.builder()
                            .status("ERROR")
                            .message("Khóa thiết bị X-Device-Key không hợp lệ hoặc bị thiếu.")
                            .build());
        }

        HourlyTelemetryResponse response = telemetryService.processHourlyTelemetry(request);
        return ResponseEntity.ok(response);
    }

    @PostMapping({"/rooms/{roomCode}/recent", "/rooms/recent"})
    public ResponseEntity<Map<String, Object>> getRecentRoomTelemetry(
            @PathVariable(required = false) String roomCode,
            @RequestBody(required = false) fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest filter) {
        String code = roomCode != null ? roomCode : (filter != null ? filter.getRoomCode() : "ROOM_01");
        List<ElectricityHourlyReading> electricity = electricityRepository
                .findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(code.toUpperCase());
        List<WaterHourlyReading> water = waterRepository
                .findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(code.toUpperCase());

        return ResponseEntity.ok(Map.of(
                "roomCode", code.toUpperCase(),
                "electricity", electricity.stream().limit(24).toList(),
                "water", water.stream().limit(24).toList()
        ));
    }

    @PostMapping("/rooms/monthly-usage")
    public ResponseEntity<Map<String, Object>> getMonthlyRoomUsage(
            @RequestBody fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest filter) {
        if (filter == null || filter.getRoomCode() == null || filter.getRoomCode().isBlank()
                || filter.getMonth() == null || filter.getYear() == null
                || filter.getMonth() < 1 || filter.getMonth() > 12
                || filter.getYear() < 2000 || filter.getYear() > 2100) {
            return ResponseEntity.badRequest().build();
        }
        var zone = ZoneId.of("Asia/Ho_Chi_Minh");
        // Hourly readings are stamped at interval end: 00:00 belongs to the previous day.
        var from = LocalDate.of(filter.getYear(), filter.getMonth(), 1).atStartOfDay(zone).toInstant().plusMillis(1);
        var to = LocalDate.of(filter.getYear(), filter.getMonth(), 1).plusMonths(1).atStartOfDay(zone).toInstant().plusMillis(1);
        String roomCode = filter.getRoomCode().trim().toUpperCase(java.util.Locale.ROOT);
        return ResponseEntity.ok(Map.of(
                "roomCode", roomCode,
                "electricity", electricityRepository.findMonthlyReadings(roomCode, from, to),
                "water", waterRepository.findMonthlyReadings(roomCode, from, to)
        ));
    }

    @PostMapping("/rooms/interval-usage")
    @SecurityRequirement(name = "deviceKey")
    public ResponseEntity<?> getIntervalUsage(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @Valid @RequestBody fit.se.smartdormitorymanagementsystemiot.dto.UtilityIntervalRequest request) {
        if (deviceKey == null || !deviceKey.equals(expectedDeviceKey)) {
            return ResponseEntity.status(401).build();
        }
        if (!request.from().isBefore(request.to()) || request.to().isAfter(java.time.Instant.now())
                || java.time.Duration.between(request.from(), request.to()).toDays() > 366
                || request.from().getEpochSecond() % 3600 != 0 || request.from().getNano() != 0
                || request.to().getEpochSecond() % 3600 != 0 || request.to().getNano() != 0) {
            return ResponseEntity.badRequest().body(Map.of("message", "Khoảng chốt phải tròn giờ, không ở tương lai và tối đa 366 ngày"));
        }
        String code = request.roomCode().trim().toUpperCase(java.util.Locale.ROOT);
        var electricity = electricityRepository.findMonthlyReadings(code, request.from().plusMillis(1), request.to().plusMillis(1));
        var water = waterRepository.findMonthlyReadings(code, request.from().plusMillis(1), request.to().plusMillis(1));
        long expected = java.time.Duration.between(request.from(), request.to()).toHours();
        // Count distinct hours, reject gaps, duplicates, negative/reset meters and partial intervals.
        boolean electricComplete = electricity.stream().allMatch(r -> r.getMetrics()!=null)
                && fit.se.smartdormitorymanagementsystemiot.service.UtilityIntervalCoverage.complete(electricity,request.from(),request.to(),ElectricityHourlyReading::getRecordedAt,
                    r->r.getMetrics().getStartKwh(),r->r.getMetrics().getEndKwh(),r->r.getMetrics().getConsumptionKwh());
        boolean waterComplete = water.stream().allMatch(r -> r.getMetrics()!=null)
                && fit.se.smartdormitorymanagementsystemiot.service.UtilityIntervalCoverage.complete(water,request.from(),request.to(),WaterHourlyReading::getRecordedAt,
                    r->r.getMetrics().getStartM3(),r->r.getMetrics().getEndM3(),r->r.getMetrics().getConsumptionM3());
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("roomCode",code);result.put("from",request.from());result.put("to",request.to());
        result.put("expectedHours",expected);result.put("electricityHours",electricity.size());result.put("waterHours",water.size());result.put("complete",electricComplete&&waterComplete);
        result.put("electricityKwh",electricity.stream().filter(r->r.getMetrics()!=null).mapToDouble(r->r.getMetrics().getConsumptionKwh()).sum());
        result.put("waterM3",water.stream().filter(r->r.getMetrics()!=null).mapToDouble(r->r.getMetrics().getConsumptionM3()).sum());
        if(electricComplete){result.put("electricityStartKwh",electricity.getFirst().getMetrics().getStartKwh());result.put("electricityEndKwh",electricity.getLast().getMetrics().getEndKwh());}
        if(waterComplete){result.put("waterStartM3",water.getFirst().getMetrics().getStartM3());result.put("waterEndM3",water.getLast().getMetrics().getEndM3());}
        result.put("electricityReadingIds",electricity.stream().map(ElectricityHourlyReading::getId).toList());
        result.put("waterReadingIds",water.stream().map(WaterHourlyReading::getId).toList());
        return ResponseEntity.ok(result);
    }

    @PostMapping("/summary")
    public ResponseEntity<fit.se.smartdormitorymanagementsystemiot.dto.UtilitySummaryDto> getSummary(
            @RequestBody(required = false) fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest filter) {
        String building = filter != null ? filter.resolveBuilding() : null;
        Integer month = filter != null ? filter.getMonth() : null;
        Integer year = filter != null ? filter.getYear() : null;
        return ResponseEntity.ok(telemetryService.getSummary(building, month, year));
    }

    @PostMapping("/analytics")
    public ResponseEntity<fit.se.smartdormitorymanagementsystemiot.dto.UtilityAnalyticsDto> getAnalytics(
            @RequestBody(required = false) fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest filter) {
        String building = filter != null ? filter.resolveBuilding() : null;
        Integer month = filter != null ? filter.getMonth() : null;
        Integer year = filter != null ? filter.getYear() : null;
        return ResponseEntity.ok(telemetryService.getAnalytics(building, month, year));
    }

    @PostMapping("/rooms")
    public ResponseEntity<List<fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomItemDto>> getRooms(
            @RequestBody(required = false) fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest filter) {
        String building = filter != null ? filter.resolveBuilding() : null;
        Integer month = filter != null ? filter.getMonth() : null;
        Integer year = filter != null ? filter.getYear() : null;
        String status = filter != null ? filter.getStatus() : null;
        String keyword = filter != null ? filter.getKeyword() : null;
        return ResponseEntity.ok(telemetryService.getRoomList(building, month, year, status, keyword));
    }

    @PostMapping({"/rooms/{roomCode}/details", "/rooms/details"})
    public ResponseEntity<fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomDetailDto> getRoomDetails(
            @PathVariable(required = false) String roomCode,
            @RequestBody(required = false) fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest filter) {
        String code = roomCode != null ? roomCode : (filter != null ? filter.getRoomCode() : null);
        if (code == null || code.isBlank()) return ResponseEntity.badRequest().build();
        var detail = telemetryService.getRoomDetail(code);
        return detail != null ? ResponseEntity.ok(detail) : ResponseEntity.notFound().build();
    }

    @PostMapping("/emergency")
    @SecurityRequirement(name = "deviceKey")
    public ResponseEntity<Map<String, Object>> receiveEmergencyAlert(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @RequestBody Map<String, Object> payload) {

        if (deviceKey == null || !deviceKey.equals(expectedDeviceKey)) {
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNAUTHORIZED)
                    .body(Map.of("status", "ERROR", "message", "Khóa thiết bị X-Device-Key không hợp lệ hoặc bị thiếu."));
        }

        String deviceId = payload.get("deviceId") != null ? String.valueOf(payload.get("deviceId")) : "ESP32_IOT_01";
        String roomCode = payload.get("roomCode") != null ? String.valueOf(payload.get("roomCode")).toUpperCase() : "A101";
        String rawType = payload.get("type") != null ? String.valueOf(payload.get("type")) : "OVERLOAD";
        String type = switch (rawType.toUpperCase()) {
            case "OVERLOAD_DANGER", "POWER_OVERLOAD" -> "OVERLOAD";
            case "WATER_LEAKAGE_CRITICAL", "NIGHT_WATER_LEAK" -> "LEAK_SUSPECTED";
            default -> rawType.toUpperCase();
        };
        String severity = payload.get("severity") != null ? String.valueOf(payload.get("severity")) : "DANGER";
        String message = payload.get("message") != null ? String.valueOf(payload.get("message")) : "Cắt điện khẩn cấp do quá tải";

        String hourBucket = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHH"));
        String eventId = String.format("EVT-%s-%s-%s-%s", hourBucket, deviceId, roomCode, type);

        if (alertDeliveryRepository.findByEventId(eventId).isPresent()) {
            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Sự kiện khẩn cấp đã được tiếp nhận trước đó",
                    "eventId", eventId));
        }

        fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument alertDoc =
                fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument.builder()
                .id(eventId)
                .eventId(eventId)
                .deviceId(deviceId)
                .roomCode(roomCode)
                .dataSource("ESP32_IOT_01".equalsIgnoreCase(deviceId) ? "REAL" : "SIMULATED")
                .detection(fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument.DetectionData.builder()
                        .type(type)
                        .severity(severity)
                        .riskScore(1.0)
                        .ruleRisk(1.0)
                        .mlElectricRisk(0.0)
                        .mlWaterRisk(0.0)
                        .detectedAt(java.time.Instant.now())
                        .readingIds(java.util.Collections.emptyList())
                        .reasons(java.util.Collections.singletonList(message))
                        .modelVersion("emergency_direct")
                        .build())
                .delivery(fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument.DeliveryData.builder()
                        .status("PENDING")
                        .attemptCount(0)
                        .nextAttemptAt(java.time.Instant.now())
                        .build())
                .createdAt(java.time.Instant.now())
                .updatedAt(java.time.Instant.now())
                .build();

        alertDeliveryRepository.save(alertDoc);

        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Đã tiếp nhận cảnh báo khẩn cấp và đưa vào hàng đợi thông báo outbox",
                "eventId", eventId
        ));
    }

    @PostMapping({"/heartbeat", "/ping"})
    public ResponseEntity<Map<String, Object>> receiveHeartbeat(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @RequestBody(required = false) Map<String, Object> payload) {

        if (deviceKey == null || !deviceKey.equals(expectedDeviceKey)) {
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNAUTHORIZED)
                    .body(Map.of("status", "ERROR", "message", "Khóa thiết bị X-Device-Key không hợp lệ hoặc bị thiếu."));
        }

        return ResponseEntity.ok(Map.of(
                "status", "OK",
                "message", "Nhận heartbeat thành công",
                "timestamp", java.time.Instant.now().toString()
        ));
    }
}
