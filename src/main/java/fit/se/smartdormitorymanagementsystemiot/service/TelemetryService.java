package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryRequest;
import fit.se.smartdormitorymanagementsystemiot.dto.HourlyTelemetryResponse;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityAnalyticsDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomDetailDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityRoomItemDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilitySummaryDto;
import fit.se.smartdormitorymanagementsystemiot.models.AnomalyMeta;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import fit.se.smartdormitorymanagementsystemiot.models.RoomSnapshot;
import fit.se.smartdormitorymanagementsystemiot.models.TimeContext;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

/** Tiếp nhận số đo giờ của thiết bị và tổng hợp điện nước cho các màn hình quản lý. */
@Service
public class TelemetryService {
    private static final Logger LOGGER = LoggerFactory.getLogger(TelemetryService.class);
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHH");
    /** Chênh chỉ số tối thiểu (kWh) giữa hai bản ghi liền nhau để coi là thiết bị bị gián đoạn. */
    private static final double COUNTER_GAP_KWH = 0.01;
    private static final Set<String> REAL_DEVICE_IDS = Set.of("ESP32_IOT_01", "ESP32_A101");

    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;
    private final HourlyTelemetryRepository hourlyTelemetryRepository;
    private final TelemetryRiskEvaluator telemetryRiskEvaluator;
    private final TelemetryUpdateNotifier telemetryUpdateNotifier;
    private final UtilityUsageAggregator usage;

    public TelemetryService(
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            HourlyTelemetryRepository hourlyTelemetryRepository,
            TelemetryRiskEvaluator telemetryRiskEvaluator,
            TelemetryUpdateNotifier telemetryUpdateNotifier,
            UtilityUsageAggregator usage) {
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.hourlyTelemetryRepository = hourlyTelemetryRepository;
        this.telemetryRiskEvaluator = telemetryRiskEvaluator;
        this.telemetryUpdateNotifier = telemetryUpdateNotifier;
        this.usage = usage;
    }

    // ── Tiếp nhận số đo giờ ──────────────────────────────────────────────────────────

    /**
     * Lưu một bản ghi giờ: số đo điện, số đo nước, bản ghi tổng hợp (chấm rủi ro ngay), rồi báo server có số liệu
     * mới. Mỗi thiết bị chỉ có một bản ghi cho một giờ; gửi lại giờ đã có được bỏ qua.
     */
    public HourlyTelemetryResponse processHourlyTelemetry(HourlyTelemetryRequest request) {
        Instant recordedAt = request.getTimestamp() != null ? request.getTimestamp() : Instant.now();
        ZonedDateTime time = recordedAt.atZone(VN_ZONE);
        String hourKey = time.format(HOUR_FORMATTER);
        String docId = request.getDeviceId() + "_" + hourKey;
        if (hourlyTelemetryRepository.existsById(docId)) {
            LOGGER.info("Ignoring duplicate telemetry for device/hour: {}", docId);
            return HourlyTelemetryResponse.builder()
                    .status("SUCCESS")
                    .message("Telemetry for this device and hour was already recorded.")
                    .detectedAnomalies(List.of())
                    .processedAt(Instant.now())
                    .build();
        }

        TimeContext timeContext = TimeContext.of(time);
        RoomSnapshot room = resolveRoom(request);
        normalizeFlatPayload(request, room.getRoomCode());
        List<String> qualityFlags = qualityFlags(request, room.getRoomCode(), recordedAt);
        List<String> anomalies = new ArrayList<>();

        String elecId = null;
        if (request.getElectricity() != null) {
            ElectricityHourlyReading elecDoc = buildElectricityReading(
                    request.getDeviceId(), recordedAt, room, timeContext, request.getElectricity(), anomalies);
            electricityRepository.save(elecDoc);
            elecId = elecDoc.getId();
            LOGGER.info("Đã lưu chỉ số điện phòng {}: {} kWh", room.getRoomCode(), elecDoc.getMetrics().getConsumptionKwh());
        }
        String waterId = null;
        if (request.getWater() != null) {
            WaterHourlyReading waterDoc = buildWaterReading(
                    request.getDeviceId(), recordedAt, room, timeContext, request.getWater(), anomalies);
            waterRepository.save(waterDoc);
            waterId = waterDoc.getId();
            LOGGER.info("Đã lưu chỉ số nước phòng {}: {} m3", room.getRoomCode(), waterDoc.getMetrics().getConsumptionM3());
        }

        saveAndEvaluate(buildHourlyDocument(request, docId, hourKey, recordedAt, room, qualityFlags));

        if (elecId != null || waterId != null) {
            // Báo server để đẩy WebSocket "có số liệu giờ mới" cho web và mobile.
            telemetryUpdateNotifier.record(room.getRoomCode(), recordedAt);
        }
        return HourlyTelemetryResponse.builder()
                .status(anomalies.isEmpty() ? "SUCCESS" : "WARNING")
                .message(anomalies.isEmpty()
                        ? "Dữ liệu điện nước theo giờ đã được tiếp nhận và lưu vào MongoDB thành công."
                        : "Dữ liệu đã được lưu, hệ thống phát hiện có " + anomalies.size() + " bất thường/rủi ro.")
                .electricityReadingId(elecId)
                .waterReadingId(waterId)
                .detectedAnomalies(anomalies)
                .processedAt(Instant.now())
                .build();
    }

    /** Lưu bản ghi giờ tổng hợp rồi chấm rủi ro; bản ghi cùng giờ đến đồng thời được bỏ qua. */
    private void saveAndEvaluate(HourlyTelemetryDocument hourlyDoc) {
        try {
            hourlyTelemetryRepository.insert(hourlyDoc);
            telemetryRiskEvaluator.evaluateTelemetryRisk(hourlyDoc);
        } catch (DuplicateKeyException duplicate) {
            LOGGER.info("Duplicate device/hour arrived concurrently: {}", hourlyDoc.getId());
        } catch (Exception e) {
            LOGGER.error("Lỗi khi lưu HourlyTelemetryDocument và đánh giá rủi ro: {}", e.getMessage(), e);
            throw new IllegalStateException("Failed to persist unified hourly telemetry", e);
        }
    }

    /**
     * Firmware cũ gửi trường phẳng ({@code energyKwh}, {@code totalLiters}...): đổi sang dạng lồng nhau, lấy chỉ số
     * đầu từ bản ghi gần nhất của phòng.
     */
    private void normalizeFlatPayload(HourlyTelemetryRequest request, String roomCode) {
        if (request.getElectricity() == null && (request.getEnergyKwh() != null || request.getPower() != null)) {
            double energy = request.getEnergyKwh() != null ? request.getEnergyKwh() : 0.0;
            double previous = electricityRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomCode)
                    .map(r -> r.getMetrics().getEndKwh())
                    .orElse(energy);
            double power = request.getPower() != null ? request.getPower() : 0.0;
            double voltage = request.getVoltage() != null ? request.getVoltage() : 220.0;
            request.setElectricity(HourlyTelemetryRequest.ElectricityPayload.builder()
                    .startKwh(previous)
                    .endKwh(energy)
                    .consumptionKwh(Math.max(0.0, round(energy - previous, 3)))
                    .peakPowerW(power)
                    .avgPowerW(power)
                    .minVoltageV(voltage)
                    .avgVoltageV(voltage)
                    .maxCurrentA(request.getCurrent() != null ? request.getCurrent() : 0.0)
                    .build());
        }
        if (request.getWater() == null && (request.getTotalLiters() != null || request.getFlowRate() != null)) {
            double endM3 = (request.getTotalLiters() != null ? request.getTotalLiters() : 0.0) / 1000.0;
            double previousM3 = waterRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomCode)
                    .map(r -> r.getMetrics().getEndM3())
                    .orElse(endM3);
            double consumptionM3 = Math.max(0.0, round(endM3 - previousM3, 4));
            double flow = request.getFlowRate() != null ? request.getFlowRate() : 0.0;
            request.setWater(HourlyTelemetryRequest.WaterPayload.builder()
                    .startM3(previousM3)
                    .endM3(endM3)
                    .consumptionM3(consumptionM3)
                    .consumptionLiters(round(consumptionM3 * 1000.0, 1))
                    .activeMinutes(request.getFlowRate() != null && request.getFlowRate() > 0.1 ? 5.0 : 0.0)
                    .avgFlowRateLpm(flow)
                    .peakFlowRateLpm(flow)
                    .build());
        }
    }

    /**
     * Cờ chất lượng của thiết bị gửi kèm, thêm {@code COUNTER_GAP} khi chỉ số đầu giờ lớn hơn chỉ số cuối của
     * bản ghi trước: thiết bị đã mất điện/mất mạng qua mốc giờ nhưng công tơ vẫn đếm. Phần chênh không thuộc
     * giờ nào nên không đưa vào số liệu theo giờ; khi chốt kỳ vẫn được tính theo chỉ số cộng dồn.
     */
    private List<String> qualityFlags(HourlyTelemetryRequest request, String roomCode, Instant recordedAt) {
        List<String> flags = new ArrayList<>(request.getQualityFlags() != null ? request.getQualityFlags() : List.of());
        Double start = request.getElectricity() != null ? request.getElectricity().getStartKwh() : null;
        if (start == null || flags.contains("COUNTER_GAP")) {
            return flags;
        }
        electricityRepository.findFirstByRoom_RoomCodeAndRecordedAtLessThanOrderByRecordedAtDesc(roomCode, recordedAt)
                .map(previous -> previous.getMetrics() != null ? previous.getMetrics().getEndKwh() : null)
                .filter(previousEnd -> start - previousEnd > COUNTER_GAP_KWH)
                .ifPresent(previousEnd -> flags.add("COUNTER_GAP"));
        return flags;
    }

    /** Phòng từ payload (Backend đã điền theo thiết bị đăng ký); thiếu thì suy ra từ mã phòng. */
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

        int floor = request.getFloor() != null && request.getFloor() > 0 ? request.getFloor() : floorFromRoomCode(roomCode);
        String roomId = request.getRoomId() != null && !request.getRoomId().isBlank()
                ? request.getRoomId()
                : "room-" + roomCode.toLowerCase();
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

    /** Tầng = các chữ số trừ hai số cuối của mã phòng (A101 → 1, B1203 → 12); không suy ra được thì tầng 1. */
    private static int floorFromRoomCode(String roomCode) {
        String digits = roomCode.replaceAll("[^0-9]", "");
        if (digits.length() >= 3) {
            try {
                return Integer.parseInt(digits.substring(0, digits.length() - 2));
            } catch (NumberFormatException ignored) {
                // Quá nhiều chữ số: dùng tầng mặc định.
            }
        }
        return 1;
    }

    private HourlyTelemetryDocument buildHourlyDocument(HourlyTelemetryRequest request, String docId, String hourKey,
            Instant recordedAt, RoomSnapshot room, List<String> qualityFlags) {
        Instant now = Instant.now();
        var electricity = request.getElectricity();
        var water = request.getWater();
        return HourlyTelemetryDocument.builder()
                .id(docId)
                .deviceId(request.getDeviceId())
                .roomCode(room.getRoomCode())
                .buildingCode(room.getBuildingCode())
                .floor(room.getFloor())
                .occupantsCount(room.getOccupantsCount())
                .dataSource(REAL_DEVICE_IDS.stream().anyMatch(id -> id.equalsIgnoreCase(request.getDeviceId()))
                        ? "REAL" : "SIMULATED")
                .timestamp(recordedAt)
                .hourKey(hourKey)
                .schemaVersion(request.getSchemaVersion() != null ? request.getSchemaVersion() : "1.0.0")
                .intervalStart(request.getIntervalStart() != null ? request.getIntervalStart() : recordedAt.minusSeconds(3600))
                .intervalEnd(request.getIntervalEnd() != null ? request.getIntervalEnd() : recordedAt)
                .receivedAt(now)
                .sequenceNumber(request.getSequenceNumber())
                .firmwareVersion(request.getFirmwareVersion() != null ? request.getFirmwareVersion() : "v1.2.0-pzem-flow")
                .rssi(request.getRssi())
                .activeSeconds(request.getActiveSeconds())
                .sampleCount(request.getSampleCount())
                .sensorReadOk(request.getSensorReadOk() != null ? request.getSensorReadOk() : true)
                .isBackfill(request.getIsBackfill() != null ? request.getIsBackfill() : false)
                .qualityFlags(qualityFlags)
                .electricity(electricity == null ? null : HourlyTelemetryDocument.ElectricityReadingData.builder()
                        .startKwh(electricity.getStartKwh())
                        .endKwh(electricity.getEndKwh())
                        .consumptionKwh(electricity.getConsumptionKwh())
                        .peakPowerW(electricity.getPeakPowerW())
                        .avgPowerW(electricity.getAvgPowerW())
                        .minVoltageV(electricity.getMinVoltageV())
                        .avgVoltageV(electricity.getAvgVoltageV())
                        .maxCurrentA(electricity.getMaxCurrentA())
                        .powerFactor(electricity.getPowerFactor())
                        .frequency(electricity.getFrequency())
                        .build())
                .water(water == null ? null : HourlyTelemetryDocument.WaterReadingData.builder()
                        .startM3(water.getStartM3())
                        .endM3(water.getEndM3())
                        .consumptionM3(water.getConsumptionM3())
                        .consumptionLiters(water.getConsumptionLiters())
                        .activeMinutes(water.getActiveMinutes())
                        .activeSeconds(water.getActiveSeconds())
                        .avgFlowRateLpm(water.getAvgFlowRateLpm())
                        .peakFlowRateLpm(water.getPeakFlowRateLpm())
                        .build())
                .riskProcessing(HourlyTelemetryDocument.RiskProcessingData.builder()
                        .status("PENDING")
                        .attemptCount(0)
                        .nextAttemptAt(now)
                        .build())
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    /** Bản ghi điện của giờ kèm nhãn bất thường (quá tải, sụt áp, có người mà không dùng điện). */
    private ElectricityHourlyReading buildElectricityReading(
            String deviceId,
            Instant recordedAt,
            RoomSnapshot room,
            TimeContext context,
            HourlyTelemetryRequest.ElectricityPayload payload,
            List<String> anomalies) {
        double start = valueOr(payload.getStartKwh(), 0.0);
        double end = valueOr(payload.getEndKwh(), start);
        double consumption = payload.getConsumptionKwh() != null
                ? payload.getConsumptionKwh()
                : Math.max(0.0, round(end - start, 3));
        double peakPower = valueOr(payload.getPeakPowerW(), 0.0);
        double avgPower = valueOr(payload.getAvgPowerW(), consumption * 1000.0);
        double minVoltage = valueOr(payload.getMinVoltageV(), 220.0);
        double avgVoltage = valueOr(payload.getAvgVoltageV(), 220.0);
        double maxCurrent = valueOr(payload.getMaxCurrentA(), 0.0);

        AnomalyMeta label;
        if (peakPower >= 2200.0) {
            label = anomaly("OVERLOAD", 0.95,
                    String.format("CẢNH BÁO QUÁ TẢI: Công suất đỉnh đạt %.1fW vượt ngưỡng 2200W!", peakPower), anomalies);
        } else if (minVoltage > 0 && minVoltage < 190.0) {
            label = anomaly("VOLTAGE_DROP", 0.70,
                    String.format("CẢNH BÁO SỤT ÁP: Điện áp thấp nhất %.1fV dưới ngưỡng an toàn 190V!", minVoltage), anomalies);
        } else if (room.getOccupantsCount() > 0 && consumption == 0.0 && avgPower == 0.0) {
            label = new AnomalyMeta("ZERO_CONSUMPTION", 0.40, "Phòng có người nhưng không phát sinh điện năng trong 1 giờ.");
        } else {
            label = new AnomalyMeta("NORMAL", 0.0, "Tiêu thụ bình thường");
        }

        return ElectricityHourlyReading.builder()
                .id("elec_" + room.getRoomCode().toLowerCase() + "_" + recordedAt.atZone(VN_ZONE).format(HOUR_FORMATTER))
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
                .aiLabel(label)
                .createdAt(Instant.now())
                .build();
    }

    /** Bản ghi nước của giờ kèm nhãn bất thường (nghi rò rỉ ban đêm, dùng quá nhiều). */
    private WaterHourlyReading buildWaterReading(
            String deviceId,
            Instant recordedAt,
            RoomSnapshot room,
            TimeContext context,
            HourlyTelemetryRequest.WaterPayload payload,
            List<String> anomalies) {
        double start = valueOr(payload.getStartM3(), 0.0);
        double end = valueOr(payload.getEndM3(), start);
        double consumptionM3 = payload.getConsumptionM3() != null
                ? payload.getConsumptionM3()
                : Math.max(0.0, round(end - start, 4));
        double consumptionLiters = payload.getConsumptionLiters() != null
                ? payload.getConsumptionLiters()
                : round(consumptionM3 * 1000.0, 1);
        int activeMinutes = payload.getActiveMinutes() != null ? payload.getActiveMinutes().intValue() : 0;
        double avgFlow = valueOr(payload.getAvgFlowRateLpm(), 0.0);
        double peakFlow = valueOr(payload.getPeakFlowRateLpm(), 0.0);
        int hour = context.getHourOfDay();

        AnomalyMeta label;
        if (hour >= 1 && hour <= 5 && activeMinutes >= 45 && consumptionLiters > 5.0) {
            // Chảy liên tục >= 45 phút lúc 1h-5h sáng.
            label = anomaly("LEAK_SUSPECTED", 0.90, String.format(
                    "NGUY CƠ RÒ RỈ NƯỚC: Nước chảy liên tục %d phút vào lúc %dh sáng (tiêu thụ %.1f lít)!",
                    activeMinutes, hour, consumptionLiters), anomalies);
        } else if (consumptionLiters >= 500.0) {
            label = anomaly("ABNORMAL_HIGH", 0.75, String.format(
                    "CẢNH BÁO TIÊU THỤ CAO: Lượng nước tiêu thụ %.1f lít/giờ vượt ngưỡng sinh hoạt thông thường!",
                    consumptionLiters), anomalies);
        } else {
            label = new AnomalyMeta("NORMAL", 0.0, "Lưu lượng nước bình thường");
        }

        return WaterHourlyReading.builder()
                .id("water_" + room.getRoomCode().toLowerCase() + "_" + recordedAt.atZone(VN_ZONE).format(HOUR_FORMATTER))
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
                .aiLabel(label)
                .createdAt(Instant.now())
                .build();
    }

    /** Nhãn bất thường; ghi chú được đưa vào danh sách bất thường trả cho thiết bị. */
    private static AnomalyMeta anomaly(String status, double riskScore, String note, List<String> anomalies) {
        anomalies.add(note);
        return new AnomalyMeta(status, riskScore, note);
    }

    // ── Tổng hợp cho màn hình quản lý ────────────────────────────────────────────────

    public UtilitySummaryDto getSummary(String buildingCode, Integer month, Integer year) {
        Document filter = utilityFilter(buildingCode, month, year);
        UtilityUsageAggregator.Totals elec = usage.totals(UtilityUsageAggregator.Kind.ELECTRICITY, filter);
        UtilityUsageAggregator.Totals water = usage.totals(UtilityUsageAggregator.Kind.WATER, filter);

        Set<String> roomCodes = union(elec.rooms(), water.rooms());
        Set<String> occupiedRoomCodes = union(elec.occupiedRooms(), water.occupiedRooms());
        Set<String> deviceIds = union(elec.devices(), water.devices());

        return UtilitySummaryDto.builder()
                .totalElectricityKwh(round(elec.consumption(), 1))
                .totalWaterM3(round(water.consumption(), 2))
                .totalCost(null)
                .occupiedRooms(occupiedRoomCodes.size())
                .totalRooms(roomCodes.size())
                .anomalyRoomsCount((int) (elec.anomalies() + water.anomalies()))
                .activeDevicesCount(deviceIds.size())
                .build();
    }

    public UtilityAnalyticsDto getAnalytics(String buildingCode, Integer month, Integer year) {
        int targetYear = year != null ? year : ZonedDateTime.now(VN_ZONE).getYear();
        int targetMonth = month != null && month >= 1 && month <= 12 ? month : 12;
        // Cộng dồn theo tháng ngay trong MongoDB, không nạp số đo theo giờ của cả năm vào bộ nhớ.
        Document yearFilter = utilityFilter(buildingCode, null, targetYear);
        Map<Integer, double[]> electricityByMonth = usage.byMonth(UtilityUsageAggregator.Kind.ELECTRICITY, yearFilter);
        Map<Integer, double[]> waterByMonth = usage.byMonth(UtilityUsageAggregator.Kind.WATER, yearFilter);
        List<UtilityAnalyticsDto.MonthlyTrendPoint> trends = new ArrayList<>();
        for (int index = 1; index <= targetMonth; index++) {
            double[] e = electricityByMonth.getOrDefault(index, new double[2]);
            double[] w = waterByMonth.getOrDefault(index, new double[2]);
            if (e[1] + w[1] == 0) continue;
            trends.add(new UtilityAnalyticsDto.MonthlyTrendPoint(index, round(e[0], 3), round(w[0], 4)));
        }

        List<UtilityRoomItemDto> rooms = getRoomList(buildingCode, month, targetYear, null, null);
        Map<String, double[]> totalsByBuilding = new TreeMap<>();
        for (UtilityRoomItemDto room : rooms) {
            if (room.getBuildingCode() == null) continue;
            double[] totals = totalsByBuilding.computeIfAbsent(room.getBuildingCode(), key -> new double[2]);
            totals[0] += room.getElectricityKwh();
            totals[1] += room.getWaterM3();
        }
        double totalKwh = rooms.stream().mapToDouble(UtilityRoomItemDto::getElectricityKwh).sum();
        List<UtilityAnalyticsDto.BuildingUsagePoint> byBuilding = new ArrayList<>();
        totalsByBuilding.forEach((building, totals) -> byBuilding.add(new UtilityAnalyticsDto.BuildingUsagePoint(
                building, totals[0], totals[1], totalKwh > 0 ? Math.round(totals[0] / totalKwh * 1000.0) / 10.0 : 0.0)));
        List<UtilityAnalyticsDto.TopRoomUsagePoint> topRooms = rooms.stream()
                .sorted(Comparator.comparingDouble(UtilityRoomItemDto::getElectricityKwh).reversed())
                .limit(5)
                .map(room -> new UtilityAnalyticsDto.TopRoomUsagePoint(
                        room.getRoomCode(), room.getBuildingCode(), room.getElectricityKwh(), room.getWaterM3()))
                .toList();
        return UtilityAnalyticsDto.builder().trends(trends).byBuilding(byBuilding).topRooms(topRooms).build();
    }

    public List<UtilityRoomItemDto> getRoomList(String buildingCode, Integer month, Integer year, String status, String keyword) {
        Document filter = utilityFilter(buildingCode, month, year);
        Map<String, UtilityRoomItemDto> map = new TreeMap<>();

        for (UtilityUsageAggregator.RoomUsage e : usage.byRoom(UtilityUsageAggregator.Kind.ELECTRICITY, filter)) {
            UtilityRoomItemDto item = map.computeIfAbsent(e.roomCode(), code -> newRoomItem(code, e));
            item.setHasElectricityData(e.hasData());
            item.setElectricityKwh(e.consumption());
            item.setStartElectricityKwh(e.start());
            item.setEndElectricityKwh(e.end());
            mergeRoomUsage(item, e);
        }
        for (UtilityUsageAggregator.RoomUsage w : usage.byRoom(UtilityUsageAggregator.Kind.WATER, filter)) {
            UtilityRoomItemDto item = map.computeIfAbsent(w.roomCode(), code -> newRoomItem(code, w));
            item.setHasWaterData(w.hasData());
            item.setWaterM3(w.consumption());
            item.setStartWaterM3(w.start());
            item.setEndWaterM3(w.end());
            mergeRoomUsage(item, w);
        }
        // Giá điện nước thuộc biểu giá theo phiên bản của server chính, IoT không tính tiền.
        for (UtilityRoomItemDto item : map.values()) {
            item.setElectricityKwh(round(item.getElectricityKwh(), 3));
            item.setWaterM3(round(item.getWaterM3(), 4));
            item.setElectricityCost(null);
            item.setWaterCost(null);
            item.setTotalCost(null);
        }

        List<UtilityRoomItemDto> result = new ArrayList<>(map.values());
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim().toLowerCase();
            result = result.stream()
                    .filter(r -> r.getRoomCode().toLowerCase().contains(kw) || r.getBuildingCode().toLowerCase().contains(kw))
                    .toList();
        }
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            result = result.stream().filter(r -> status.equalsIgnoreCase(r.getStatus())).toList();
        }
        return result;
    }

    /** Chi tiết phòng: số đo hiện tại và 24 giờ gần nhất của điện và nước; {@code null} nếu phòng chưa có số đo. */
    public UtilityRoomDetailDto getRoomDetail(String roomCode) {
        String code = roomCode.toUpperCase();
        List<ElectricityHourlyReading> elecList = electricityRepository.findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(code);
        List<WaterHourlyReading> waterList = waterRepository.findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(code);
        ElectricityHourlyReading latestElec = elecList.isEmpty() ? null : elecList.getFirst();
        WaterHourlyReading latestWater = waterList.isEmpty() ? null : waterList.getFirst();
        if (latestElec == null && latestWater == null) return null;

        List<String> anomalyList = new ArrayList<>();
        collectAnomalyNotes(elecList, ElectricityHourlyReading::getAiLabel, anomalyList);
        collectAnomalyNotes(waterList, WaterHourlyReading::getAiLabel, anomalyList);

        RoomSnapshot room = latestElec != null && latestElec.getRoom() != null ? latestElec.getRoom()
                : latestWater != null ? latestWater.getRoom() : null;
        var elecMetrics = latestElec != null ? latestElec.getMetrics() : null;
        var waterMetrics = latestWater != null ? latestWater.getMetrics() : null;
        return UtilityRoomDetailDto.builder()
                .roomCode(code)
                .buildingCode(room != null ? room.getBuildingCode() : null)
                .floor(room != null ? room.getFloor() : 0)
                .occupantsCount(room != null ? room.getOccupantsCount() : 0)
                .lastReportedAt(latest(latestElec != null ? latestElec.getRecordedAt() : null,
                        latestWater != null ? latestWater.getRecordedAt() : null))
                .currentVoltageV(elecMetrics != null ? elecMetrics.getAvgVoltageV() : 0.0)
                .currentCurrentA(elecMetrics != null ? elecMetrics.getMaxCurrentA() : 0.0)
                .currentPowerW(elecMetrics != null ? elecMetrics.getAvgPowerW() : 0.0)
                .currentEnergyKwh(elecMetrics != null ? elecMetrics.getEndKwh() : 0.0)
                .currentFlowRateLpm(waterMetrics != null ? waterMetrics.getAvgFlowRateLpm() : 0.0)
                .currentTotalLiters(waterMetrics != null ? waterMetrics.getEndM3() * 1000.0 : 0.0)
                .hasAnomaly(!anomalyList.isEmpty())
                .anomalyDescriptions(anomalyList)
                .electricityHourly(elecList)
                .waterHourly(waterList)
                .build();
    }

    /** Ghi chú (không trùng) của các bản ghi có nhãn khác NORMAL. */
    private static <T> void collectAnomalyNotes(List<T> readings, Function<T, AnomalyMeta> label, List<String> notes) {
        for (T reading : readings) {
            AnomalyMeta meta = label.apply(reading);
            if (meta != null && !"NORMAL".equalsIgnoreCase(meta.getStatus()) && meta.getNote() != null
                    && !notes.contains(meta.getNote())) {
                notes.add(meta.getNote());
            }
        }
    }

    private static Instant latest(Instant first, Instant second) {
        if (first == null) return second;
        if (second == null) return first;
        return first.isAfter(second) ? first : second;
    }

    /** Bộ lọc tòa nhà / tháng / năm dạng Document để dùng trong aggregation. */
    private static Document utilityFilter(String buildingCode, Integer month, Integer year) {
        Query query = new Query();
        if (buildingCode != null && !buildingCode.isBlank() && !"all".equalsIgnoreCase(buildingCode)) {
            query.addCriteria(Criteria.where("room.buildingCode").is(buildingCode.toUpperCase()));
        }
        if (month != null && (month < 1 || month > 12)) {
            throw new IllegalArgumentException("month must be between 1 and 12");
        }
        if (month != null || year != null) {
            int targetYear = year != null ? year : ZonedDateTime.now(VN_ZONE).getYear();
            LocalDate startDate = LocalDate.of(targetYear, month != null ? month : 1, 1);
            Instant start = startDate.atStartOfDay(VN_ZONE).toInstant();
            Instant end = (month != null ? startDate.plusMonths(1) : startDate.plusYears(1))
                    .atStartOfDay(VN_ZONE).toInstant();
            query.addCriteria(Criteria.where("recordedAt").gte(start).lt(end));
        }
        return query.getQueryObject();
    }

    private static UtilityRoomItemDto newRoomItem(String code, UtilityUsageAggregator.RoomUsage usage) {
        return UtilityRoomItemDto.builder()
                .id("util-" + code)
                .roomCode(code)
                .buildingCode(usage.buildingCode() != null ? usage.buildingCode() : "A")
                .floor(usage.floor())
                .occupantsCount(usage.occupantsCount())
                .status("normal")
                .hasAnomaly(false)
                .lastReportedAt(usage.lastReportedAt())
                .build();
    }

    /** Lần báo số đo gần nhất và trạng thái bất thường gộp từ cả điện lẫn nước. */
    private static void mergeRoomUsage(UtilityRoomItemDto item, UtilityUsageAggregator.RoomUsage usage) {
        item.setLastReportedAt(latest(item.getLastReportedAt(), usage.lastReportedAt()));
        if (usage.hasAnomaly()) {
            item.setHasAnomaly(true);
            item.setStatus("anomaly");
            item.setAnomalyDescription(usage.anomalyNote());
        }
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> result = new HashSet<>(first);
        result.addAll(second);
        return result;
    }

    private static double valueOr(Double value, double fallback) {
        return value != null ? value : fallback;
    }

    private static double round(double value, int digits) {
        double scale = Math.pow(10, digits);
        return Math.round(value * scale) / scale;
    }
}
