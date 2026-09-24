package fit.se.smartdormitorymanagementsystemiot.controller;

import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryResponse;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.service.TelemetryService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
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
    private final fit.se.smartdormitorymanagementsystemiot.service.RoomTelemetrySimulationService simulationService;
    private final String expectedDeviceKey;

    public TelemetryController(
            TelemetryService telemetryService,
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            fit.se.smartdormitorymanagementsystemiot.service.RoomTelemetrySimulationService simulationService,
            @org.springframework.beans.factory.annotation.Value("${app.iot.device-key}") String expectedDeviceKey) {
        this.telemetryService = telemetryService;
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.simulationService = simulationService;
        this.expectedDeviceKey = expectedDeviceKey;
    }

    @PostMapping("/hourly")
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
                .findByRoom_RoomCodeOrderByRecordedAtDesc(code.toUpperCase());
        List<WaterHourlyReading> water = waterRepository
                .findByRoom_RoomCodeOrderByRecordedAtDesc(code.toUpperCase());

        return ResponseEntity.ok(Map.of(
                "roomCode", code.toUpperCase(),
                "electricity", electricity.stream().limit(24).toList(),
                "water", water.stream().limit(24).toList()
        ));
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
        String code = roomCode != null ? roomCode : (filter != null ? filter.getRoomCode() : "ROOM_01");
        return ResponseEntity.ok(telemetryService.getRoomDetail(code));
    }

    @PostMapping("/simulate/seed")
    public ResponseEntity<Map<String, Object>> seedSimulatedData(
            @RequestBody(required = false) Map<String, Object> body) {
        int hours = 48;
        if (body != null && body.containsKey("hours")) {
            try {
                hours = Integer.parseInt(String.valueOf(body.get("hours")));
            } catch (Exception ignored) {
            }
        }
        int count = simulationService.seedPastHoursData(hours);
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "message", "Đã nạp thành công " + count + " bản ghi dữ liệu mô phỏng cho các phòng KTX.",
                "hours", hours,
                "roomsCount", fit.se.smartdormitorymanagementsystemiot.service.RoomTelemetrySimulationService.SIMULATED_ROOMS.size()
        ));
    }
}
