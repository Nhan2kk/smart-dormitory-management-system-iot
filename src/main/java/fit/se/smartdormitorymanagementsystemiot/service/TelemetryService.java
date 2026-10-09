package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryResponse;
import fit.se.smartdormitorymanagementsystemiot.models.AnomalyMeta;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.RoomSnapshot;
import fit.se.smartdormitorymanagementsystemiot.models.TimeContext;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityAnalyticsDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomDetailDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomItemDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilitySummaryDto;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class TelemetryService {
    private static final Logger LOGGER = LoggerFactory.getLogger(TelemetryService.class);
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHH");


    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;
    private final MongoTemplate mongoTemplate;
    private final fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository hourlyTelemetryRepository;
    private final TelemetryRiskEvaluator telemetryRiskEvaluator;
    private final TelemetryUpdateNotifier telemetryUpdateNotifier;

    public TelemetryService(
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            MongoTemplate mongoTemplate,
            fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository hourlyTelemetryRepository,
            TelemetryRiskEvaluator telemetryRiskEvaluator,
            TelemetryUpdateNotifier telemetryUpdateNotifier) {
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.mongoTemplate = mongoTemplate;
        this.hourlyTelemetryRepository = hourlyTelemetryRepository;
        this.telemetryRiskEvaluator = telemetryRiskEvaluator;
        this.telemetryUpdateNotifier = telemetryUpdateNotifier;
    }

    public HourlyTelemetryResponse processHourlyTelemetry(HourlyTelemetryRequest request) {
        Instant recordedAt = request.getTimestamp() != null ? request.getTimestamp() : Instant.now();
        ZonedDateTime zdt = recordedAt.atZone(VN_ZONE);
        String hourKey = zdt.format(HOUR_FORMATTER);
        String docId = request.getDeviceId() + "_" + hourKey;
        if (hourlyTelemetryRepository.existsById(docId)) {
            LOGGER.info("Ignoring duplicate telemetry for device/hour: {}", docId);
            return HourlyTelemetryResponse.builder()
                    .status("SUCCESS")
                    .message("Telemetry for this device and hour was already recorded.")
                    .detectedAnomalies(java.util.Collections.emptyList())
                    .processedAt(Instant.now())
                    .build();
        }

        TimeContext timeContext = TimeContext.builder()
                .hourOfDay(zdt.getHour())
                .dayOfWeek(zdt.getDayOfWeek().getValue())
                .isWeekend(zdt.getDayOfWeek().getValue() >= 6)
                .build();

        RoomSnapshot roomSnapshot = resolveRoom(request);
        List<String> anomalies = new ArrayList<>();
        String elecId = null;
        String waterId = null;

        // Tự động tương thích với payload dạng phẳng (flat fields) từ ESP32
        if (request.getElectricity() == null && (request.getEnergyKwh() != null || request.getPower() != null)) {
            Double energy = request.getEnergyKwh() != null ? request.getEnergyKwh() : 0.0;
            Double prev = electricityRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomSnapshot.getRoomCode())
                    .map(r -> r.getMetrics().getEndKwh())
                    .orElse(energy);
            request.setElectricity(HourlyTelemetryRequest.ElectricityPayload.builder()
                    .startKwh(prev)
                    .endKwh(energy)
                    .consumptionKwh(Math.max(0.0, Math.round((energy - prev) * 1000.0) / 1000.0))
                    .peakPowerW(request.getPower() != null ? request.getPower() : 0.0)
                    .avgPowerW(request.getPower() != null ? request.getPower() : 0.0)
                    .minVoltageV(request.getVoltage() != null ? request.getVoltage() : 220.0)
                    .avgVoltageV(request.getVoltage() != null ? request.getVoltage() : 220.0)
                    .maxCurrentA(request.getCurrent() != null ? request.getCurrent() : 0.0)
                    .build());
        }

        if (request.getWater() == null && (request.getTotalLiters() != null || request.getFlowRate() != null)) {
            Double totalL = request.getTotalLiters() != null ? request.getTotalLiters() : 0.0;
            Double endM3 = totalL / 1000.0;
            Double prevM3 = waterRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomSnapshot.getRoomCode())
                    .map(r -> r.getMetrics().getEndM3())
                    .orElse(endM3);
            Double consM3 = Math.max(0.0, Math.round((endM3 - prevM3) * 10000.0) / 10000.0);
            request.setWater(HourlyTelemetryRequest.WaterPayload.builder()
                    .startM3(prevM3)
                    .endM3(endM3)
                    .consumptionM3(consM3)
                    .consumptionLiters(Math.round(consM3 * 1000.0 * 10.0) / 10.0)
                    .activeMinutes(request.getFlowRate() != null && request.getFlowRate() > 0.1 ? 5.0 : 0.0)
                    .avgFlowRateLpm(request.getFlowRate() != null ? request.getFlowRate() : 0.0)
                    .peakFlowRateLpm(request.getFlowRate() != null ? request.getFlowRate() : 0.0)
                    .build());
        }

        // Xử lý Điện
        if (request.getElectricity() != null) {
            ElectricityHourlyReading elecDoc = buildElectricityReading(
                    request.getDeviceId(),
                    recordedAt,
                    roomSnapshot,
                    timeContext,
                    request.getElectricity(),
                    anomalies);
            electricityRepository.save(elecDoc);
            elecId = elecDoc.getId();
            LOGGER.info("Đã lưu chỉ số điện phòng {}: {} kWh", roomSnapshot.getRoomCode(), elecDoc.getMetrics().getConsumptionKwh());
        }

        // Xử lý Nước
        if (request.getWater() != null) {
            WaterHourlyReading waterDoc = buildWaterReading(
                    request.getDeviceId(),
                    recordedAt,
                    roomSnapshot,
                    timeContext,
                    request.getWater(),
                    anomalies);
            waterRepository.save(waterDoc);
            waterId = waterDoc.getId();
            LOGGER.info("Đã lưu chỉ số nước phòng {}: {} m3", roomSnapshot.getRoomCode(), waterDoc.getMetrics().getConsumptionM3());
        }

        // Lưu bản ghi telemetry hợp nhất vào iot_hourly_telemetry và đánh giá rủi ro
        try {
            boolean isRealDevice = "ESP32_IOT_01".equalsIgnoreCase(request.getDeviceId())
                    || "ESP32_A101".equalsIgnoreCase(request.getDeviceId());

            if (hourlyTelemetryRepository.existsById(docId)) {
                LOGGER.info("Bỏ qua gói telemetry trùng device/hour: {}", docId);
            } else {
            fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument hourlyDoc =
                    fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument.builder()
                    .id(docId)
                    .deviceId(request.getDeviceId())
                    .roomCode(roomSnapshot.getRoomCode())
                    .buildingCode(roomSnapshot.getBuildingCode())
                    .floor(roomSnapshot.getFloor())
                    .occupantsCount(roomSnapshot.getOccupantsCount())
                    .dataSource(isRealDevice ? "REAL" : "SIMULATED")
                    .timestamp(recordedAt)
                    .hourKey(hourKey)
                    .schemaVersion(request.getSchemaVersion() != null ? request.getSchemaVersion() : "1.0.0")
                    .intervalStart(request.getIntervalStart() != null ? request.getIntervalStart() : recordedAt.minusSeconds(3600))
                    .intervalEnd(request.getIntervalEnd() != null ? request.getIntervalEnd() : recordedAt)
                    .receivedAt(Instant.now())
                    .sequenceNumber(request.getSequenceNumber())
                    .firmwareVersion(request.getFirmwareVersion() != null ? request.getFirmwareVersion() : "v1.2.0-pzem-flow")
                    .rssi(request.getRssi())
                    .activeSeconds(request.getActiveSeconds())
                    .sampleCount(request.getSampleCount())
                    .sensorReadOk(request.getSensorReadOk() != null ? request.getSensorReadOk() : true)
                    .isBackfill(request.getIsBackfill() != null ? request.getIsBackfill() : false)
                    .qualityFlags(request.getQualityFlags() != null ? request.getQualityFlags() : java.util.Collections.emptyList())
                    .electricity(request.getElectricity() != null ? fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument.ElectricityReadingData.builder()
                            .startKwh(request.getElectricity().getStartKwh())
                            .endKwh(request.getElectricity().getEndKwh())
                            .consumptionKwh(request.getElectricity().getConsumptionKwh())
                            .peakPowerW(request.getElectricity().getPeakPowerW())
                            .avgPowerW(request.getElectricity().getAvgPowerW())
                            .minVoltageV(request.getElectricity().getMinVoltageV())
                            .avgVoltageV(request.getElectricity().getAvgVoltageV())
                            .maxCurrentA(request.getElectricity().getMaxCurrentA())
                            .powerFactor(request.getElectricity().getPowerFactor())
                            .frequency(request.getElectricity().getFrequency())
                            .build() : null)
                    .water(request.getWater() != null ? fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument.WaterReadingData.builder()
                            .startM3(request.getWater().getStartM3())
                            .endM3(request.getWater().getEndM3())
                            .consumptionM3(request.getWater().getConsumptionM3())
                            .consumptionLiters(request.getWater().getConsumptionLiters())
                            .activeMinutes(request.getWater().getActiveMinutes())
                            .activeSeconds(request.getWater().getActiveSeconds())
                            .avgFlowRateLpm(request.getWater().getAvgFlowRateLpm())
                            .peakFlowRateLpm(request.getWater().getPeakFlowRateLpm())
                            .build() : null)
                    .riskProcessing(fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument.RiskProcessingData.builder()
                            .status("PENDING")
                            .attemptCount(0)
                            .nextAttemptAt(Instant.now())
                            .build())
                    .createdAt(Instant.now())
                    .updatedAt(Instant.now())
                    .build();

            hourlyTelemetryRepository.insert(hourlyDoc);
            telemetryRiskEvaluator.evaluateTelemetryRisk(hourlyDoc);
            }
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            LOGGER.info("Duplicate device/hour arrived concurrently: {}", docId);
        } catch (Exception e) {
            LOGGER.error("Lỗi khi lưu HourlyTelemetryDocument và đánh giá rủi ro: {}", e.getMessage(), e);
            throw new IllegalStateException("Failed to persist unified hourly telemetry", e);
        }

        if (elecId != null || waterId != null) {
            // Báo server để đẩy WebSocket "có số liệu giờ mới" cho web và mobile.
            telemetryUpdateNotifier.record(roomSnapshot.getRoomCode(), recordedAt);
        }

        String status = anomalies.isEmpty() ? "SUCCESS" : "WARNING";
        String message = anomalies.isEmpty()
                ? "Dữ liệu điện nước theo giờ đã được tiếp nhận và lưu vào MongoDB thành công."
                : "Dữ liệu đã được lưu, hệ thống phát hiện có " + anomalies.size() + " bất thường/rủi ro.";

        return HourlyTelemetryResponse.builder()
                .status(status)
                .message(message)
                .electricityReadingId(elecId)
                .waterReadingId(waterId)
                .detectedAnomalies(anomalies)
                .processedAt(Instant.now())
                .build();
    }

    private RoomSnapshot resolveRoom(HourlyTelemetryRequest request) {
        String roomCode = request.getRoomCode() != null && !request.getRoomCode().isBlank()
                ? request.getRoomCode().toUpperCase()
                : "A101";

        String buildingCode = request.getBuildingCode();
        if (buildingCode == null || buildingCode.isBlank()) {
            buildingCode = roomCode.replaceAll("[^A-Za-z]", "");
            if (buildingCode.isBlank()) {
                buildingCode = "A";
            }
        }

        int floor = request.getFloor() != null && request.getFloor() > 0 ? request.getFloor() : 1;
        if (request.getFloor() == null || request.getFloor() <= 0) {
            String digits = roomCode.replaceAll("[^0-9]", "");
            if (digits.length() >= 3) {
                try {
                    floor = Integer.parseInt(digits.substring(0, digits.length() - 2));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        String roomId = request.getRoomId();
        if (roomId == null || roomId.isBlank()) {
            roomId = "room-" + roomCode.toLowerCase();
        }

        int occupants = request.getOccupantsCount() != null && request.getOccupantsCount() >= 0
                ? request.getOccupantsCount()
                : 4;

        return RoomSnapshot.builder()
                .roomId(roomId)
                .roomCode(roomCode)
                .buildingCode(buildingCode)
                .floor(floor)
                .occupantsCount(occupants)
                .build();
    }

    private ElectricityHourlyReading buildElectricityReading(
            String deviceId,
            Instant recordedAt,
            RoomSnapshot room,
            TimeContext context,
            HourlyTelemetryRequest.ElectricityPayload payload,
            List<String> anomalies) {

        double start = payload.getStartKwh() != null ? payload.getStartKwh() : 0.0;
        double end = payload.getEndKwh() != null ? payload.getEndKwh() : start;
        double consumption = payload.getConsumptionKwh() != null
                ? payload.getConsumptionKwh()
                : Math.max(0.0, Math.round((end - start) * 1000.0) / 1000.0);

        double peakPower = payload.getPeakPowerW() != null ? payload.getPeakPowerW() : 0.0;
        double avgPower = payload.getAvgPowerW() != null ? payload.getAvgPowerW() : (consumption * 1000.0);
        double minVoltage = payload.getMinVoltageV() != null ? payload.getMinVoltageV() : 220.0;
        double avgVoltage = payload.getAvgVoltageV() != null ? payload.getAvgVoltageV() : 220.0;
        double maxCurrent = payload.getMaxCurrentA() != null ? payload.getMaxCurrentA() : 0.0;

        String status = "NORMAL";
        double riskScore = 0.0;
        String note = "Tiêu thụ bình thường";

        if (peakPower >= 2200.0) {
            status = "OVERLOAD";
            riskScore = 0.95;
            note = String.format("CẢNH BÁO QUÁ TẢI: Công suất đỉnh đạt %.1fW vượt ngưỡng 2200W!", peakPower);
            anomalies.add(note);
        } else if (minVoltage > 0 && minVoltage < 190.0) {
            status = "VOLTAGE_DROP";
            riskScore = 0.70;
            note = String.format("CẢNH BÁO SỤT ÁP: Điện áp thấp nhất %.1fV dưới ngưỡng an toàn 190V!", minVoltage);
            anomalies.add(note);
        } else if (room.getOccupantsCount() > 0 && consumption == 0.0 && avgPower == 0.0) {
            status = "ZERO_CONSUMPTION";
            riskScore = 0.40;
            note = "Phòng có người nhưng không phát sinh điện năng trong 1 giờ.";
        }

        String docId = "elec_" + room.getRoomCode().toLowerCase() + "_" + recordedAt.atZone(VN_ZONE).format(HOUR_FORMATTER);

        return ElectricityHourlyReading.builder()
                .id(docId)
                .deviceId(deviceId)
                .recordedAt(recordedAt)
                .room(room)
                .metrics(ElectricityHourlyReading.ElectricityMetrics.builder()
                        .startKwh(start)
                        .endKwh(end)
                        .consumptionKwh(consumption)
                        .peakPowerW(peakPower)
                        .avgPowerW(avgPower)
                        .minVoltageV(minVoltage)
                        .avgVoltageV(avgVoltage)
                        .maxCurrentA(maxCurrent)
                        .build())
                .context(context)
                .aiLabel(AnomalyMeta.builder()
                        .status(status)
                        .riskScore(riskScore)
                        .note(note)
                        .build())
                .createdAt(Instant.now())
                .build();
    }

    private WaterHourlyReading buildWaterReading(
            String deviceId,
            Instant recordedAt,
            RoomSnapshot room,
            TimeContext context,
            HourlyTelemetryRequest.WaterPayload payload,
            List<String> anomalies) {

        double start = payload.getStartM3() != null ? payload.getStartM3() : 0.0;
        double end = payload.getEndM3() != null ? payload.getEndM3() : start;
        double consumptionM3 = payload.getConsumptionM3() != null
                ? payload.getConsumptionM3()
                : Math.max(0.0, Math.round((end - start) * 10000.0) / 10000.0);

        double consumptionLiters = payload.getConsumptionLiters() != null
                ? payload.getConsumptionLiters()
                : Math.round(consumptionM3 * 1000.0 * 10.0) / 10.0;

        int activeMinutes = payload.getActiveMinutes() != null ? payload.getActiveMinutes().intValue() : 0;
        double avgFlow = payload.getAvgFlowRateLpm() != null ? payload.getAvgFlowRateLpm() : 0.0;
        double peakFlow = payload.getPeakFlowRateLpm() != null ? payload.getPeakFlowRateLpm() : 0.0;

        String status = "NORMAL";
        boolean leakSuspected = false;
        double riskScore = 0.0;
        String note = "Lưu lượng nước bình thường";

        // Bắt rò rỉ nước: Chảy liên tục >= 45 phút ban đêm (1h - 5h sáng)
        if (context.getHourOfDay() >= 1 && context.getHourOfDay() <= 5 && activeMinutes >= 45 && consumptionLiters > 5.0) {
            status = "LEAK_SUSPECTED";
            leakSuspected = true;
            riskScore = 0.90;
            note = String.format("NGUY CƠ RÒ RỈ NƯỚC: Nước chảy liên tục %d phút vào lúc %dh sáng (tiêu thụ %.1f lít)!",
                    activeMinutes, context.getHourOfDay(), consumptionLiters);
            anomalies.add(note);
        } else if (consumptionLiters >= 500.0) {
            status = "ABNORMAL_HIGH";
            riskScore = 0.75;
            note = String.format("CẢNH BÁO TIÊU THỤ CAO: Lượng nước tiêu thụ %.1f lít/giờ vượt ngưỡng sinh hoạt thông thường!", consumptionLiters);
            anomalies.add(note);
        }

        String docId = "water_" + room.getRoomCode().toLowerCase() + "_" + recordedAt.atZone(VN_ZONE).format(HOUR_FORMATTER);

        return WaterHourlyReading.builder()
                .id(docId)
                .deviceId(deviceId)
                .recordedAt(recordedAt)
                .room(room)
                .metrics(WaterHourlyReading.WaterMetrics.builder()
                        .startM3(start)
                        .endM3(end)
                        .consumptionM3(consumptionM3)
                        .consumptionLiters(consumptionLiters)
                        .activeMinutes(activeMinutes)
                        .avgFlowRateLpm(avgFlow)
                        .peakFlowRateLpm(peakFlow)
                        .build())
                .context(context)
                .aiLabel(AnomalyMeta.builder()
                        .status(status)
                        .riskScore(riskScore)
                        .note(note)
                        .build())
                .createdAt(Instant.now())
                .build();
    }

    private void applyUtilityFilters(Query query, String buildingCode, Integer month, Integer year) {
        if (buildingCode != null && !buildingCode.isBlank() && !"all".equalsIgnoreCase(buildingCode)) {
            query.addCriteria(Criteria.where("room.buildingCode").is(buildingCode.toUpperCase()));
        }
        if (month != null && (month < 1 || month > 12)) {
            throw new IllegalArgumentException("month must be between 1 and 12");
        }
        if (month != null || year != null) {
            int targetYear = year != null ? year : ZonedDateTime.now(VN_ZONE).getYear();
            java.time.LocalDate startDate = java.time.LocalDate.of(targetYear, month != null ? month : 1, 1);
            Instant start = startDate.atStartOfDay(VN_ZONE).toInstant();
            Instant end = (month != null ? startDate.plusMonths(1) : startDate.plusYears(1))
                    .atStartOfDay(VN_ZONE).toInstant();
            query.addCriteria(Criteria.where("recordedAt").gte(start).lt(end));
        }
    }

    public UtilitySummaryDto getSummary(String buildingCode, Integer month, Integer year) {
        Query query = new Query();
        applyUtilityFilters(query, buildingCode, month, year);

        List<ElectricityHourlyReading> elecReadings = mongoTemplate.find(query, ElectricityHourlyReading.class);
        List<WaterHourlyReading> waterReadings = mongoTemplate.find(query, WaterHourlyReading.class);

        double totalElec = elecReadings.stream()
                .mapToDouble(r -> r.getMetrics() != null ? r.getMetrics().getConsumptionKwh() : 0.0)
                .sum();
        double totalWater = waterReadings.stream()
                .mapToDouble(r -> r.getMetrics() != null ? r.getMetrics().getConsumptionM3() : 0.0)
                .sum();

        long anomalyCount = elecReadings.stream().filter(r -> r.getAiLabel() != null && !"NORMAL".equalsIgnoreCase(r.getAiLabel().getStatus())).count()
                + waterReadings.stream().filter(r -> r.getAiLabel() != null && !"NORMAL".equalsIgnoreCase(r.getAiLabel().getStatus())).count();

        java.util.Set<String> roomCodes = new java.util.HashSet<>();
        java.util.Set<String> occupiedRoomCodes = new java.util.HashSet<>();
        java.util.Set<String> deviceIds = new java.util.HashSet<>();
        for (ElectricityHourlyReading reading : elecReadings) {
            if (reading.getRoom() != null && reading.getRoom().getRoomCode() != null) {
                roomCodes.add(reading.getRoom().getRoomCode());
                if (reading.getRoom().getOccupantsCount() > 0) occupiedRoomCodes.add(reading.getRoom().getRoomCode());
            }
            if (reading.getDeviceId() != null) deviceIds.add(reading.getDeviceId());
        }
        for (WaterHourlyReading reading : waterReadings) {
            if (reading.getRoom() != null && reading.getRoom().getRoomCode() != null) {
                roomCodes.add(reading.getRoom().getRoomCode());
                if (reading.getRoom().getOccupantsCount() > 0) occupiedRoomCodes.add(reading.getRoom().getRoomCode());
            }
            if (reading.getDeviceId() != null) deviceIds.add(reading.getDeviceId());
        }
        long totalRooms = roomCodes.size();
        long occupiedRooms = occupiedRoomCodes.size();


        return UtilitySummaryDto.builder()
                .totalElectricityKwh(Math.round(totalElec * 10.0) / 10.0)
                .totalWaterM3(Math.round(totalWater * 100.0) / 100.0)
                .totalCost(null)
                .occupiedRooms((int) occupiedRooms)
                .totalRooms((int) totalRooms)
                .anomalyRoomsCount((int) anomalyCount)
                .activeDevicesCount(deviceIds.size())
                .build();
    }

    public UtilityAnalyticsDto getAnalytics(String buildingCode, Integer month, Integer year) {
        int targetYear = year != null ? year : ZonedDateTime.now(VN_ZONE).getYear();
        int targetMonth = month != null && month >= 1 && month <= 12 ? month : 12;
        Query yearQuery = new Query();
        applyUtilityFilters(yearQuery, buildingCode, null, targetYear);
        List<ElectricityHourlyReading> electricity = mongoTemplate.find(yearQuery, ElectricityHourlyReading.class);
        List<WaterHourlyReading> water = mongoTemplate.find(yearQuery, WaterHourlyReading.class);

        double[] monthlyElectricity = new double[13];
        double[] monthlyWater = new double[13];
        int[] monthlyRecords = new int[13];
        for (ElectricityHourlyReading reading : electricity) {
            if (reading.getRecordedAt() == null || reading.getMetrics() == null) continue;
            int index = reading.getRecordedAt().atZone(VN_ZONE).getMonthValue();
            if (index <= targetMonth) {
                monthlyElectricity[index] += reading.getMetrics().getConsumptionKwh();
                monthlyRecords[index]++;
            }
        }
        for (WaterHourlyReading reading : water) {
            if (reading.getRecordedAt() == null || reading.getMetrics() == null) continue;
            int index = reading.getRecordedAt().atZone(VN_ZONE).getMonthValue();
            if (index <= targetMonth) {
                monthlyWater[index] += reading.getMetrics().getConsumptionM3();
                monthlyRecords[index]++;
            }
        }
        List<UtilityAnalyticsDto.MonthlyTrendPoint> trends = new ArrayList<>();
        for (int index = 1; index <= targetMonth; index++) {
            if (monthlyRecords[index] == 0) continue;
            trends.add(new UtilityAnalyticsDto.MonthlyTrendPoint(
                    index, Math.round(monthlyElectricity[index] * 1000.0) / 1000.0,
                    Math.round(monthlyWater[index] * 10000.0) / 10000.0));
        }

        List<UtilityRoomItemDto> rooms = getRoomList(buildingCode, month, targetYear, null, null);
        java.util.Map<String, double[]> totalsByBuilding = new java.util.TreeMap<>();
        for (UtilityRoomItemDto room : rooms) {
            if (room.getBuildingCode() == null) continue;
            double[] totals = totalsByBuilding.computeIfAbsent(room.getBuildingCode(), key -> new double[2]);
            totals[0] += room.getElectricityKwh();
            totals[1] += room.getWaterM3();
        }
        double totalKwh = rooms.stream().mapToDouble(UtilityRoomItemDto::getElectricityKwh).sum();
        List<UtilityAnalyticsDto.BuildingUsagePoint> byBuilding = new ArrayList<>();
        for (var entry : totalsByBuilding.entrySet()) {
            double[] totals = entry.getValue();
            byBuilding.add(new UtilityAnalyticsDto.BuildingUsagePoint(
                    entry.getKey(), totals[0], totals[1],
                    totalKwh > 0 ? Math.round(totals[0] / totalKwh * 1000.0) / 10.0 : 0.0));
        }
        List<UtilityAnalyticsDto.TopRoomUsagePoint> topRooms = rooms.stream()
                .sorted(java.util.Comparator.comparingDouble(UtilityRoomItemDto::getElectricityKwh).reversed())
                .limit(5)
                .map(room -> new UtilityAnalyticsDto.TopRoomUsagePoint(
                        room.getRoomCode(), room.getBuildingCode(), room.getElectricityKwh(), room.getWaterM3()))
                .toList();
        return UtilityAnalyticsDto.builder().trends(trends).byBuilding(byBuilding).topRooms(topRooms).build();
    }

    public List<UtilityRoomItemDto> getRoomList(String buildingCode, Integer month, Integer year, String status, String keyword) {
        Query query = new Query();
        applyUtilityFilters(query, buildingCode, month, year);
        query.with(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.ASC, "recordedAt"));

        List<ElectricityHourlyReading> elecReadings = mongoTemplate.find(query, ElectricityHourlyReading.class);
        List<WaterHourlyReading> waterReadings = mongoTemplate.find(query, WaterHourlyReading.class);

        java.util.Map<String, UtilityRoomItemDto> map = new java.util.LinkedHashMap<>();

        for (ElectricityHourlyReading e : elecReadings) {
            if (e.getRoom() == null || e.getRoom().getRoomCode() == null) continue;
            String code = e.getRoom().getRoomCode().toUpperCase();
            UtilityRoomItemDto item = map.computeIfAbsent(code, k -> UtilityRoomItemDto.builder()
                    .id("util-" + code)
                    .roomCode(code)
                    .buildingCode(e.getRoom().getBuildingCode() != null ? e.getRoom().getBuildingCode() : "A")
                    .floor(e.getRoom().getFloor())
                    .occupantsCount(e.getRoom().getOccupantsCount())
                    .status("normal")
                    .hasAnomaly(false)
                    .lastReportedAt(e.getRecordedAt())
                    .build());

            if (e.getMetrics() != null) {
                item.setHasElectricityData(true);
                item.setElectricityKwh(item.getElectricityKwh() + e.getMetrics().getConsumptionKwh());
                item.setEndElectricityKwh(Math.max(item.getEndElectricityKwh(), e.getMetrics().getEndKwh()));
                if (item.getStartElectricityKwh() == 0.0) {
                    item.setStartElectricityKwh(e.getMetrics().getStartKwh());
                }
            }

            if (e.getAiLabel() != null && !"NORMAL".equalsIgnoreCase(e.getAiLabel().getStatus())) {
                item.setHasAnomaly(true);
                item.setStatus("anomaly");
                item.setAnomalyDescription(e.getAiLabel().getNote());
            }
        }

        for (WaterHourlyReading w : waterReadings) {
            if (w.getRoom() == null || w.getRoom().getRoomCode() == null) continue;
            String code = w.getRoom().getRoomCode().toUpperCase();
            UtilityRoomItemDto item = map.computeIfAbsent(code, k -> UtilityRoomItemDto.builder()
                    .id("util-" + code)
                    .roomCode(code)
                    .buildingCode(w.getRoom().getBuildingCode() != null ? w.getRoom().getBuildingCode() : "A")
                    .floor(w.getRoom().getFloor())
                    .occupantsCount(w.getRoom().getOccupantsCount())
                    .status("normal")
                    .hasAnomaly(false)
                    .lastReportedAt(w.getRecordedAt())
                    .build());

            if (w.getMetrics() != null) {
                item.setHasWaterData(true);
                item.setWaterM3(item.getWaterM3() + w.getMetrics().getConsumptionM3());
                item.setEndWaterM3(Math.max(item.getEndWaterM3(), w.getMetrics().getEndM3()));
                if (item.getStartWaterM3() == 0.0) {
                    item.setStartWaterM3(w.getMetrics().getStartM3());
                }
            }

            if (w.getAiLabel() != null && !"NORMAL".equalsIgnoreCase(w.getAiLabel().getStatus())) {
                item.setHasAnomaly(true);
                item.setStatus("anomaly");
                item.setAnomalyDescription(w.getAiLabel().getNote());
            }
        }

        // Tính chi phí
        for (UtilityRoomItemDto item : map.values()) {
            item.setElectricityKwh(Math.round(item.getElectricityKwh() * 1000.0) / 1000.0);
            item.setWaterM3(Math.round(item.getWaterM3() * 10000.0) / 10000.0);
            // Pricing belongs to the main server's versioned dormitory-wide tariff.
            item.setElectricityCost(null);
            item.setWaterCost(null);
            item.setTotalCost(null);
        }

        List<UtilityRoomItemDto> result = new ArrayList<>(map.values());

        // Nếu keyword được cung cấp
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim().toLowerCase();
            result = result.stream()
                    .filter(r -> r.getRoomCode().toLowerCase().contains(kw) || r.getBuildingCode().toLowerCase().contains(kw))
                    .toList();
        }

        // Nếu lọc theo status
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            result = result.stream()
                    .filter(r -> status.equalsIgnoreCase(r.getStatus()))
                    .toList();
        }

        return result;
    }

    public UtilityRoomDetailDto getRoomDetail(String roomCode) {
        String code = roomCode.toUpperCase();
        List<ElectricityHourlyReading> elecList = electricityRepository.findByRoom_RoomCodeOrderByRecordedAtDesc(code);
        List<WaterHourlyReading> waterList = waterRepository.findByRoom_RoomCodeOrderByRecordedAtDesc(code);

        ElectricityHourlyReading latestElec = elecList.isEmpty() ? null : elecList.getFirst();
        WaterHourlyReading latestWater = waterList.isEmpty() ? null : waterList.getFirst();
        if (latestElec == null && latestWater == null) return null;

        List<String> anomalyList = new ArrayList<>();
        for (ElectricityHourlyReading e : elecList.stream().limit(24).toList()) {
            if (e.getAiLabel() != null && !"NORMAL".equalsIgnoreCase(e.getAiLabel().getStatus()) && e.getAiLabel().getNote() != null) {
                if (!anomalyList.contains(e.getAiLabel().getNote())) anomalyList.add(e.getAiLabel().getNote());
            }
        }
        for (WaterHourlyReading w : waterList.stream().limit(24).toList()) {
            if (w.getAiLabel() != null && !"NORMAL".equalsIgnoreCase(w.getAiLabel().getStatus()) && w.getAiLabel().getNote() != null) {
                if (!anomalyList.contains(w.getAiLabel().getNote())) anomalyList.add(w.getAiLabel().getNote());
            }
        }

        return UtilityRoomDetailDto.builder()
                .roomCode(code)
                .buildingCode(latestElec != null && latestElec.getRoom() != null ? latestElec.getRoom().getBuildingCode()
                        : latestWater.getRoom() != null ? latestWater.getRoom().getBuildingCode() : null)
                .floor(latestElec != null && latestElec.getRoom() != null ? latestElec.getRoom().getFloor()
                        : latestWater.getRoom() != null ? latestWater.getRoom().getFloor() : 0)
                .occupantsCount(latestElec != null && latestElec.getRoom() != null ? latestElec.getRoom().getOccupantsCount()
                        : latestWater.getRoom() != null ? latestWater.getRoom().getOccupantsCount() : 0)
                .lastReportedAt(latestElec == null ? latestWater.getRecordedAt()
                        : latestWater == null ? latestElec.getRecordedAt()
                        : latestElec.getRecordedAt().isAfter(latestWater.getRecordedAt())
                            ? latestElec.getRecordedAt() : latestWater.getRecordedAt())
                .currentVoltageV(latestElec != null && latestElec.getMetrics() != null ? latestElec.getMetrics().getAvgVoltageV() : 0.0)
                .currentCurrentA(latestElec != null && latestElec.getMetrics() != null ? latestElec.getMetrics().getMaxCurrentA() : 0.0)
                .currentPowerW(latestElec != null && latestElec.getMetrics() != null ? latestElec.getMetrics().getAvgPowerW() : 0.0)
                .currentEnergyKwh(latestElec != null && latestElec.getMetrics() != null ? latestElec.getMetrics().getEndKwh() : 0.0)
                .currentFlowRateLpm(latestWater != null && latestWater.getMetrics() != null ? latestWater.getMetrics().getAvgFlowRateLpm() : 0.0)
                .currentTotalLiters(latestWater != null && latestWater.getMetrics() != null ? latestWater.getMetrics().getEndM3() * 1000.0 : 0.0)
                .hasAnomaly(!anomalyList.isEmpty())
                .anomalyDescriptions(anomalyList)
                .electricityHourly(elecList.stream().limit(24).toList())
                .waterHourly(waterList.stream().limit(24).toList())
                .build();
    }
}
