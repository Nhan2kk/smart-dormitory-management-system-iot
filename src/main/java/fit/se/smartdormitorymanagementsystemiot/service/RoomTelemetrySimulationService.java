package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.models.AnomalyMeta;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import fit.se.smartdormitorymanagementsystemiot.models.RoomSnapshot;
import fit.se.smartdormitorymanagementsystemiot.models.TimeContext;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RoomTelemetrySimulationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoomTelemetrySimulationService.class);
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private static final Pattern ROOM_CODE = Pattern.compile("^([A-Za-z]+)(\\d).*$");
    private final Random random = new Random();

    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;
    private final HourlyTelemetryRepository hourlyTelemetryRepository;
    private final TelemetryRiskEvaluator telemetryRiskEvaluator;
    private final RoomOccupancyClient roomOccupancyClient;
    private volatile int lastRoomCount;

    @Value("${app.iot.simulation.demo-leak-room:A205}")
    private String demoLeakRoom;

    public RoomTelemetrySimulationService(
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            HourlyTelemetryRepository hourlyTelemetryRepository,
            TelemetryRiskEvaluator telemetryRiskEvaluator,
            RoomOccupancyClient roomOccupancyClient) {
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.hourlyTelemetryRepository = hourlyTelemetryRepository;
        this.telemetryRiskEvaluator = telemetryRiskEvaluator;
        this.roomOccupancyClient = roomOccupancyClient;
    }

    public record RoomSimDefinition(
            String roomCode,
            String buildingCode,
            int floor,
            int occupantsCount,
            Instant occupancyAsOf,
            boolean isOccupied,
            boolean hasLeakAnomaly,
            double initialElecKwh,
            double initialWaterM3
    ) {}

    public int activeSimulationRoomCount() {
        return lastRoomCount;
    }

    private List<RoomSimDefinition> currentRooms() {
        RoomOccupancyClient.Snapshot snapshot = roomOccupancyClient.fetch();
        List<RoomSimDefinition> rooms = snapshot.rooms().stream()
                .filter(room -> !room.hasAssignedDevice() && !"MAINTENANCE".equals(room.status()))
                .map(room -> {
                    if (room.roomCode() == null || room.roomCode().isBlank()
                            || room.occupantsCount() < 0 || room.occupantsCount() > room.capacity()) {
                        throw new IllegalStateException("Invalid room occupancy snapshot for " + room.roomCode());
                    }
                    Matcher matcher = ROOM_CODE.matcher(room.roomCode());
                    if (!matcher.matches()) {
                        throw new IllegalStateException("Unsupported room code for simulation: " + room.roomCode());
                    }
                    String building = matcher.group(1).toUpperCase(Locale.ROOT);
                    int floor = Integer.parseInt(matcher.group(2));
                    int occupants = room.occupantsCount();
                    return new RoomSimDefinition(room.roomCode(), building, floor, occupants, snapshot.asOf(),
                            occupants > 0, room.roomCode().equalsIgnoreCase(demoLeakRoom),
                            40.0 + floor * 10.0 + occupants * 10.0,
                            5.0 + occupants * 2.0);
                })
                .toList();
        lastRoomCount = rooms.size();
        return rooms;
    }

    @PostConstruct
    public void initSimulatedData() {
        // Chạy bất đồng bộ trong background thread để Spring Boot khởi động xong và vượt qua Docker health check ngay lập tức
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                long currentCount = hourlyTelemetryRepository.countByDataSource("SIMULATED");
                if (currentCount > 0) {
                    LOGGER.info("Dữ liệu mô phỏng điện nước đã tồn tại trong MongoDB ({} bản ghi). Bỏ qua seed ban đầu.", currentCount);
                    return;
                }
                LOGGER.info("Bắt đầu nạp dữ liệu mô phỏng điện nước (48h) vào MongoDB dạng batch...");
                seedPastHoursData(48);
            } catch (Exception e) {
                LOGGER.error("Lỗi khi khởi tạo dữ liệu mô phỏng: {}", e.getMessage(), e);
            }
        });
    }

    /** Tạo dữ liệu cho giờ vừa hoàn tất tại mốc đầu giờ thực. */
    @Scheduled(cron = "0 0 * * * *", zone = "Asia/Ho_Chi_Minh")
    public synchronized void generateScheduledHourlyTelemetry() {
        LOGGER.info("Cron: Tự động cập nhật chỉ số điện nước theo giờ cho các phòng KTX...");
        Instant currentHour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        for (RoomSimDefinition roomDef : currentRooms()) {
            generateRoomHourTelemetry(roomDef, currentHour);
        }
    }

    /**
     * Nạp lịch sử nhiều giờ về trước dạng Batch bulk insert vào MongoDB
     */
    public synchronized int seedPastHoursData(int hoursBack) {
        if (hourlyTelemetryRepository.countByDataSource("SIMULATED") > 0) {
            LOGGER.info("Skipping initial simulation seed because hourly simulated records already exist");
            return 0;
        }
        Instant nowHour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        List<ElectricityHourlyReading> elecBatch = new ArrayList<>();
        List<WaterHourlyReading> waterBatch = new ArrayList<>();
        List<HourlyTelemetryDocument> unifiedBatch = new ArrayList<>();

        for (RoomSimDefinition roomDef : currentRooms()) {
            double runningElecKwh = roomDef.initialElecKwh;
            double runningWaterM3 = roomDef.initialWaterM3;

            for (int i = hoursBack - 1; i >= 0; i--) {
                Instant targetTime = nowHour.minus(i, ChronoUnit.HOURS);
                ZonedDateTime zdt = targetTime.atZone(VN_ZONE);

                RoomConsumptionProfile.Consumption consumption = RoomConsumptionProfile.forHour(
                        roomDef.roomCode, roomDef.occupantsCount, targetTime, roomDef.hasLeakAnomaly);
                double hourElecKwh = consumption.electricityKwh();
                double hourWaterM3 = consumption.waterM3();

                double startElec = runningElecKwh;
                runningElecKwh = Math.round((runningElecKwh + hourElecKwh) * 1000.0) / 1000.0;
                double endElec = runningElecKwh;

                double startWater = runningWaterM3;
                runningWaterM3 = Math.round((runningWaterM3 + hourWaterM3) * 10000.0) / 10000.0;
                double endWater = runningWaterM3;

                ElectricityHourlyReading elec = buildElectricityDoc(
                        roomDef, targetTime, zdt, startElec, endElec, hourElecKwh);
                WaterHourlyReading water = buildWaterDoc(
                        roomDef, targetTime, zdt, startWater, endWater, hourWaterM3);
                elecBatch.add(elec);
                waterBatch.add(water);
                unifiedBatch.add(buildUnifiedDocument(roomDef, targetTime, elec, water, "PROCESSED"));
            }
        }

        if (!elecBatch.isEmpty()) {
            electricityRepository.saveAll(elecBatch);
        }
        if (!waterBatch.isEmpty()) {
            waterRepository.saveAll(waterBatch);
        }
        if (!unifiedBatch.isEmpty()) {
            hourlyTelemetryRepository.saveAll(unifiedBatch);
        }

        int totalGenerated = elecBatch.size();
        LOGGER.info("Đã hoàn tất nạp {} bản ghi telemetry mô phỏng dạng batch cho {} phòng KTX.", totalGenerated, lastRoomCount);
        return totalGenerated;
    }

    private void generateRoomHourTelemetry(RoomSimDefinition roomDef, Instant targetTime) {
        String hourKey = targetTime.atZone(VN_ZONE).format(HOUR_FORMATTER);
        if (hourlyTelemetryRepository.existsById("SIM_" + roomDef.roomCode + "_" + hourKey)) {
            return;
        }
        ZonedDateTime zdt = targetTime.atZone(VN_ZONE);

        double prevElec = electricityRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomDef.roomCode)
                .map(r -> r.getMetrics().getEndKwh())
                .orElse(roomDef.initialElecKwh);

        double prevWater = waterRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomDef.roomCode)
                .map(r -> r.getMetrics().getEndM3())
                .orElse(roomDef.initialWaterM3);

        RoomConsumptionProfile.Consumption consumption = RoomConsumptionProfile.forHour(
                roomDef.roomCode, roomDef.occupantsCount, targetTime, roomDef.hasLeakAnomaly);
        double hourElecKwh = consumption.electricityKwh();
        double hourWaterM3 = consumption.waterM3();

        double endElec = Math.round((prevElec + hourElecKwh) * 1000.0) / 1000.0;
        double endWater = Math.round((prevWater + hourWaterM3) * 10000.0) / 10000.0;

        ElectricityHourlyReading elec = buildElectricityDoc(
                roomDef, targetTime, zdt, prevElec, endElec, hourElecKwh);
        WaterHourlyReading water = buildWaterDoc(
                roomDef, targetTime, zdt, prevWater, endWater, hourWaterM3);
        electricityRepository.save(elec);
        waterRepository.save(water);

        HourlyTelemetryDocument unified = buildUnifiedDocument(roomDef, targetTime, elec, water, "PENDING");
        if (!hourlyTelemetryRepository.existsById(unified.getId())) {
            hourlyTelemetryRepository.save(unified);
            telemetryRiskEvaluator.evaluateTelemetryRisk(unified);
        }
    }

    private HourlyTelemetryDocument buildUnifiedDocument(
            RoomSimDefinition roomDef,
            Instant targetTime,
            ElectricityHourlyReading elec,
            WaterHourlyReading water,
            String riskStatus) {
        String hourKey = targetTime.atZone(VN_ZONE).format(HOUR_FORMATTER);
        var em = elec.getMetrics();
        var wm = water.getMetrics();
        long activeSeconds = Math.round(wm.getActiveMinutes() * 60.0);
        return HourlyTelemetryDocument.builder()
                .id("SIM_" + roomDef.roomCode + "_" + hourKey)
                .deviceId("SIM_" + roomDef.roomCode)
                .roomCode(roomDef.roomCode)
                .buildingCode(roomDef.buildingCode)
                .floor(roomDef.floor)
                .occupantsCount(roomDef.occupantsCount)
                .occupancyAsOf(roomDef.occupancyAsOf)
                .simulationScenarioId(roomDef.hasLeakAnomaly
                        && targetTime.minus(1, ChronoUnit.HOURS).atZone(VN_ZONE).getHour() >= 2
                        && targetTime.minus(1, ChronoUnit.HOURS).atZone(VN_ZONE).getHour() <= 4
                        ? "DEMO_LEAK" : "NORMAL")
                .dataSource("SIMULATED")
                .timestamp(targetTime)
                .hourKey(hourKey)
                .schemaVersion("1.0.0")
                .intervalStart(targetTime.minus(1, ChronoUnit.HOURS))
                .intervalEnd(targetTime)
                .receivedAt(Instant.now())
                .firmwareVersion("simulator-1.0.0")
                .activeSeconds(activeSeconds)
                .sampleCount(60)
                .sensorReadOk(true)
                .isBackfill(!"PENDING".equals(riskStatus))
                .electricity(HourlyTelemetryDocument.ElectricityReadingData.builder()
                        .startKwh(em.getStartKwh())
                        .endKwh(em.getEndKwh())
                        .consumptionKwh(em.getConsumptionKwh())
                        .peakPowerW(em.getPeakPowerW())
                        .avgPowerW(em.getAvgPowerW())
                        .minVoltageV(em.getMinVoltageV())
                        .avgVoltageV(em.getAvgVoltageV())
                        .maxCurrentA(em.getMaxCurrentA())
                        .build())
                .water(HourlyTelemetryDocument.WaterReadingData.builder()
                        .startM3(wm.getStartM3())
                        .endM3(wm.getEndM3())
                        .consumptionM3(wm.getConsumptionM3())
                        .consumptionLiters(wm.getConsumptionLiters())
                        .activeMinutes((double) wm.getActiveMinutes())
                        .activeSeconds(activeSeconds)
                        .avgFlowRateLpm(wm.getAvgFlowRateLpm())
                        .peakFlowRateLpm(wm.getPeakFlowRateLpm())
                        .build())
                .riskProcessing(HourlyTelemetryDocument.RiskProcessingData.builder()
                        .status(riskStatus)
                        .attemptCount(0)
                        .nextAttemptAt("PENDING".equals(riskStatus) ? Instant.now() : null)
                        .processedAt("PROCESSED".equals(riskStatus) ? Instant.now() : null)
                        .incidentCreated(false)
                        .reasons("PROCESSED".equals(riskStatus)
                                ? List.of("Historical simulator seed; no realtime alert emitted")
                                : List.of())
                        .build())
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();
    }

    private ElectricityHourlyReading buildElectricityDoc(
            RoomSimDefinition roomDef,
            Instant targetTime,
            ZonedDateTime zdt,
            double startElec,
            double endElec,
            double consElecKwh) {

        int hourOfDay = zdt.getHour();
        TimeContext timeContext = TimeContext.builder()
                .hourOfDay(hourOfDay)
                .dayOfWeek(zdt.getDayOfWeek().getValue())
                .isWeekend(zdt.getDayOfWeek().getValue() >= 6)
                .build();

        RoomSnapshot roomSnapshot = RoomSnapshot.builder()
                .roomId("room-" + roomDef.roomCode.toLowerCase())
                .roomCode(roomDef.roomCode)
                .buildingCode(roomDef.buildingCode)
                .floor(roomDef.floor)
                .occupantsCount(roomDef.occupantsCount)
                .build();

        String timeStr = zdt.format(HOUR_FORMATTER);
        String elecId = "elec_" + roomDef.roomCode.toLowerCase() + "_" + timeStr;

        double avgPowerW = consElecKwh > 0 ? (consElecKwh * 1000.0) : 0.0;
        double peakPowerW = avgPowerW * (1.1 + (random.nextDouble() * 0.2));
        double voltage = roomDef.isOccupied ? (222.0 + (random.nextDouble() * 3.0)) : 220.0;
        double current = voltage > 0 ? (avgPowerW / voltage) : 0.0;

        AnomalyMeta elecLabel = AnomalyMeta.builder()
                .status("NORMAL")
                .riskScore(0.0)
                .note(roomDef.isOccupied ? "Tiêu thụ bình thường" : "Phòng trống - điện chờ mức thấp")
                .build();

        return ElectricityHourlyReading.builder()
                .id(elecId)
                .deviceId("SIM_" + roomDef.roomCode)
                .recordedAt(targetTime)
                .room(roomSnapshot)
                .metrics(ElectricityHourlyReading.ElectricityMetrics.builder()
                        .startKwh(startElec)
                        .endKwh(endElec)
                        .consumptionKwh(consElecKwh)
                        .peakPowerW(Math.round(peakPowerW * 10.0) / 10.0)
                        .avgPowerW(Math.round(avgPowerW * 10.0) / 10.0)
                        .minVoltageV(Math.round(voltage * 10.0) / 10.0)
                        .avgVoltageV(Math.round(voltage * 10.0) / 10.0)
                        .maxCurrentA(Math.round(current * 100.0) / 100.0)
                        .build())
                .context(timeContext)
                .aiLabel(elecLabel)
                .createdAt(Instant.now())
                .build();
    }

    private WaterHourlyReading buildWaterDoc(
            RoomSimDefinition roomDef,
            Instant targetTime,
            ZonedDateTime zdt,
            double startWater,
            double endWater,
            double consWaterM3) {

        int hourOfDay = zdt.minusHours(1).getHour();
        TimeContext timeContext = TimeContext.builder()
                .hourOfDay(hourOfDay)
                .dayOfWeek(zdt.getDayOfWeek().getValue())
                .isWeekend(zdt.getDayOfWeek().getValue() >= 6)
                .build();

        RoomSnapshot roomSnapshot = RoomSnapshot.builder()
                .roomId("room-" + roomDef.roomCode.toLowerCase())
                .roomCode(roomDef.roomCode)
                .buildingCode(roomDef.buildingCode)
                .floor(roomDef.floor)
                .occupantsCount(roomDef.occupantsCount)
                .build();

        String timeStr = zdt.format(HOUR_FORMATTER);
        String waterId = "water_" + roomDef.roomCode.toLowerCase() + "_" + timeStr;

        double consLiters = Math.round(consWaterM3 * 1000.0 * 10.0) / 10.0;
        int activeMins = 0;
        double flowRateLpm = 0.0;
        AnomalyMeta waterLabel;

        if (roomDef.hasLeakAnomaly && hourOfDay >= 2 && hourOfDay <= 4) {
            activeMins = 48;
            flowRateLpm = Math.round((consLiters / activeMins) * 10.0) / 10.0;
            waterLabel = AnomalyMeta.builder()
                    .status("LEAK_SUSPECTED")
                    .riskScore(0.92)
                    .note(String.format("NGUY CƠ RÒ RỈ NƯỚC: Nước chảy liên tục %d phút vào lúc %dh sáng (tiêu thụ %.1f lít)!",
                            activeMins, hourOfDay, consLiters))
                    .build();
        } else if (consLiters > 0) {
            activeMins = Math.min(40, Math.max(5, (int) (consLiters / 2.5)));
            flowRateLpm = Math.round((consLiters / activeMins) * 10.0) / 10.0;
            waterLabel = AnomalyMeta.builder()
                    .status("NORMAL")
                    .riskScore(0.0)
                    .note("Lưu lượng nước sinh hoạt bình thường")
                    .build();
        } else {
            waterLabel = AnomalyMeta.builder()
                    .status("NORMAL")
                    .riskScore(0.0)
                    .note(roomDef.isOccupied ? "Không dùng nước trong giờ này" : "Phòng trống - Không phát sinh dùng nước")
                    .build();
        }

        return WaterHourlyReading.builder()
                .id(waterId)
                .deviceId("SIM_" + roomDef.roomCode)
                .recordedAt(targetTime)
                .room(roomSnapshot)
                .metrics(WaterHourlyReading.WaterMetrics.builder()
                        .startM3(startWater)
                        .endM3(endWater)
                        .consumptionM3(consWaterM3)
                        .consumptionLiters(consLiters)
                        .activeMinutes(activeMins)
                        .avgFlowRateLpm(flowRateLpm)
                        .peakFlowRateLpm(flowRateLpm * 1.2)
                        .build())
                .context(timeContext)
                .aiLabel(waterLabel)
                .createdAt(Instant.now())
                .build();
    }

}
