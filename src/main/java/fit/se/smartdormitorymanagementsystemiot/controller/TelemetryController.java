package fit.se.smartdormitorymanagementsystemiot.controller;

import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryResponse;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityAnalyticsDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityFilterRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityIntervalRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomDetailDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomItemDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilitySummaryDto;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.service.EmergencyAlertService;
import fit.se.smartdormitorymanagementsystemiot.service.TelemetryService;
import fit.se.smartdormitorymanagementsystemiot.service.UtilityIntervalUsageService;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/iot/telemetry")
public class TelemetryController {
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String INVALID_KEY_MESSAGE = "Khóa thiết bị X-Device-Key không hợp lệ hoặc bị thiếu.";

    private final TelemetryService telemetryService;
    private final UtilityIntervalUsageService intervalUsageService;
    private final EmergencyAlertService emergencyAlertService;
    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;
    private final String expectedDeviceKey;

    public TelemetryController(
            TelemetryService telemetryService,
            UtilityIntervalUsageService intervalUsageService,
            EmergencyAlertService emergencyAlertService,
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            @Value("${app.iot.device-key}") String expectedDeviceKey) {
        this.telemetryService = telemetryService;
        this.intervalUsageService = intervalUsageService;
        this.emergencyAlertService = emergencyAlertService;
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.expectedDeviceKey = expectedDeviceKey;
    }

    @PostMapping("/hourly")
    @SecurityRequirement(name = "deviceKey")
    public ResponseEntity<HourlyTelemetryResponse> receiveHourlyTelemetry(
            @RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @Valid @RequestBody HourlyTelemetryRequest request) {
        if (!isValidDeviceKey(deviceKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(HourlyTelemetryResponse.builder().status("ERROR").message(INVALID_KEY_MESSAGE).build());
        }
        return ResponseEntity.ok(telemetryService.processHourlyTelemetry(request));
    }

    @PostMapping({"/rooms/{roomCode}/recent", "/rooms/recent"})
    public ResponseEntity<Map<String, Object>> getRecentRoomTelemetry(
            @PathVariable(required = false) String roomCode,
            @RequestBody(required = false) UtilityFilterRequest filter) {
        String code = (roomCode != null ? roomCode : filter != null ? filter.getRoomCode() : "ROOM_01").toUpperCase();
        return ResponseEntity.ok(Map.of(
                "roomCode", code,
                "electricity", electricityRepository.findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(code),
                "water", waterRepository.findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(code)));
    }

    @PostMapping("/rooms/monthly-usage")
    public ResponseEntity<Map<String, Object>> getMonthlyRoomUsage(@RequestBody UtilityFilterRequest filter) {
        if (filter == null || filter.getRoomCode() == null || filter.getRoomCode().isBlank()
                || filter.getMonth() == null || filter.getYear() == null
                || filter.getMonth() < 1 || filter.getMonth() > 12
                || filter.getYear() < 2000 || filter.getYear() > 2100) {
            return ResponseEntity.badRequest().build();
        }
        // Bản ghi giờ đóng dấu ở cuối giờ: 00:00 thuộc ngày hôm trước.
        LocalDate month = LocalDate.of(filter.getYear(), filter.getMonth(), 1);
        Instant from = month.atStartOfDay(VN_ZONE).toInstant().plusMillis(1);
        Instant to = month.plusMonths(1).atStartOfDay(VN_ZONE).toInstant().plusMillis(1);
        String roomCode = filter.getRoomCode().trim().toUpperCase(Locale.ROOT);
        return ResponseEntity.ok(Map.of(
                "roomCode", roomCode,
                "electricity", electricityRepository.findMonthlyReadings(roomCode, from, to),
                "water", waterRepository.findMonthlyReadings(roomCode, from, to)));
    }

    @PostMapping("/rooms/interval-usage")
    @SecurityRequirement(name = "deviceKey")
    public ResponseEntity<?> getIntervalUsage(
            @RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @Valid @RequestBody UtilityIntervalRequest request) {
        if (!isValidDeviceKey(deviceKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!intervalUsageService.isValidInterval(request)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Khoảng chốt phải tròn giờ, không ở tương lai và tối đa 366 ngày"));
        }
        return ResponseEntity.ok(intervalUsageService.intervalUsage(request));
    }

    @PostMapping("/summary")
    public ResponseEntity<UtilitySummaryDto> getSummary(@RequestBody(required = false) UtilityFilterRequest filter) {
        UtilityFilterRequest f = orEmpty(filter);
        return ResponseEntity.ok(telemetryService.getSummary(f.resolveBuilding(), f.getMonth(), f.getYear()));
    }

    @PostMapping("/analytics")
    public ResponseEntity<UtilityAnalyticsDto> getAnalytics(@RequestBody(required = false) UtilityFilterRequest filter) {
        UtilityFilterRequest f = orEmpty(filter);
        return ResponseEntity.ok(telemetryService.getAnalytics(f.resolveBuilding(), f.getMonth(), f.getYear()));
    }

    @PostMapping("/rooms")
    public ResponseEntity<List<UtilityRoomItemDto>> getRooms(@RequestBody(required = false) UtilityFilterRequest filter) {
        UtilityFilterRequest f = orEmpty(filter);
        return ResponseEntity.ok(telemetryService.getRoomList(
                f.resolveBuilding(), f.getMonth(), f.getYear(), f.getStatus(), f.getKeyword()));
    }

    @PostMapping({"/rooms/{roomCode}/details", "/rooms/details"})
    public ResponseEntity<UtilityRoomDetailDto> getRoomDetails(
            @PathVariable(required = false) String roomCode,
            @RequestBody(required = false) UtilityFilterRequest filter) {
        String code = roomCode != null ? roomCode : orEmpty(filter).getRoomCode();
        if (code == null || code.isBlank()) return ResponseEntity.badRequest().build();
        UtilityRoomDetailDto detail = telemetryService.getRoomDetail(code);
        return detail != null ? ResponseEntity.ok(detail) : ResponseEntity.notFound().build();
    }

    @PostMapping("/emergency")
    @SecurityRequirement(name = "deviceKey")
    public ResponseEntity<Map<String, Object>> receiveEmergencyAlert(
            @RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @RequestBody Map<String, Object> payload) {
        if (!isValidDeviceKey(deviceKey)) return unauthorized();
        return ResponseEntity.ok(emergencyAlertService.receive(payload));
    }

    @PostMapping({"/heartbeat", "/ping"})
    public ResponseEntity<Map<String, Object>> receiveHeartbeat(
            @RequestHeader(value = "X-Device-Key", required = false) String deviceKey,
            @RequestBody(required = false) Map<String, Object> payload) {
        if (!isValidDeviceKey(deviceKey)) return unauthorized();
        return ResponseEntity.ok(Map.of(
                "status", "OK",
                "message", "Nhận heartbeat thành công",
                "timestamp", Instant.now().toString()));
    }

    private boolean isValidDeviceKey(String deviceKey) {
        return deviceKey != null && deviceKey.equals(expectedDeviceKey);
    }

    private static ResponseEntity<Map<String, Object>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("status", "ERROR", "message", INVALID_KEY_MESSAGE));
    }

    private static UtilityFilterRequest orEmpty(UtilityFilterRequest filter) {
        return filter != null ? filter : new UtilityFilterRequest();
    }
}
