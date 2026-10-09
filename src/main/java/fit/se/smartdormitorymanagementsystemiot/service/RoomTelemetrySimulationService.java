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
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Sinh telemetry theo giờ cho các phòng không gắn thiết bị, dựa trên số sinh viên đang cư trú. */
@Service
public class RoomTelemetrySimulationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoomTelemetrySimulationService.class);
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private static final Pattern ROOM_CODE = Pattern.compile("^([A-Za-z]+)(\\d).*$");

    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;
    private final HourlyTelemetryRepository hourlyTelemetryRepository;
    private final TelemetryRiskEvaluator telemetryRiskEvaluator;
    private final RoomOccupancyClient roomOccupancyClient;
    private final TelemetryUpdateNotifier telemetryUpdateNotifier;

    /** Phòng chạy kịch bản rò rỉ nước ban đêm để demo; để trống là tắt. */
    @Value("${app.iot.simulation.demo-leak-room:}")
    private String demoLeakRoom;

    /** Số giờ tối đa được bù khi mô phỏng bị gián đoạn (service dừng, server lỗi...). */
    @Value("${app.iot.simulation.max-catch-up-hours:48}")
    private int maxCatchUpHours;

    /** Các ngày (yyyy-MM-dd, giờ VN) chạy kịch bản rò rỉ; để trống thì chạy mọi đêm khi đã cấu hình phòng. */
    @Value("${app.iot.simulation.demo-leak-dates:}")
    private String demoLeakDates;

    public RoomTelemetrySimulationService(
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository,
            HourlyTelemetryRepository hourlyTelemetryRepository,
            TelemetryRiskEvaluator telemetryRiskEvaluator,
            RoomOccupancyClient roomOccupancyClient,
            TelemetryUpdateNotifier telemetryUpdateNotifier) {
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
        this.hourlyTelemetryRepository = hourlyTelemetryRepository;
        this.telemetryRiskEvaluator = telemetryRiskEvaluator;
        this.roomOccupancyClient = roomOccupancyClient;
        this.telemetryUpdateNotifier = telemetryUpdateNotifier;
    }

    public record RoomSimDefinition(
            String roomCode,
            String buildingCode,
            int floor,
            int occupantsCount,
            Instant occupancyAsOf,
            double initialElecKwh,
            double initialWaterM3
    ) {}

    private List<RoomSimDefinition> currentRooms() {
        RoomOccupancyClient.Snapshot snapshot = roomOccupancyClient.fetch();
        List<RoomSimDefinition> rooms = new ArrayList<>();
        for (RoomOccupancyClient.RoomEntry room : snapshot.rooms()) {
            if (room.hasAssignedDevice() || "MAINTENANCE".equals(room.status())) {
                continue;
            }
            // Một phòng sai dữ liệu chỉ bị bỏ qua, không làm dừng mô phỏng của các phòng khác.
            if (room.roomCode() == null || room.roomCode().isBlank()
                    || room.occupantsCount() < 0 || room.occupantsCount() > room.capacity()) {
                LOGGER.warn("Bỏ qua phòng {}: số cư trú {} không hợp lệ với sức chứa {}",
                        room.roomCode(), room.occupantsCount(), room.capacity());
                continue;
            }
            Matcher matcher = ROOM_CODE.matcher(room.roomCode());
            if (!matcher.matches()) {
                LOGGER.warn("Bỏ qua phòng {}: mã phòng không đúng định dạng <tòa><tầng>...", room.roomCode());
                continue;
            }
            String building = matcher.group(1).toUpperCase(Locale.ROOT);
            int floor = Integer.parseInt(matcher.group(2));
            int occupants = room.occupantsCount();
            rooms.add(new RoomSimDefinition(room.roomCode(), building, floor, occupants, snapshot.asOf(),
                    40.0 + floor * 10.0 + occupants * 10.0,
                    5.0 + occupants * 2.0));
        }
        return rooms;
    }

    /** Sau khi khởi động (deploy), bù ngay các giờ bị thiếu thay vì chờ tới đầu giờ kế tiếp. */
    @EventListener(ApplicationReadyEvent.class)
    public void catchUpAfterStartup() {
        // Chạy nền để service vượt qua health check ngay, không chờ mô phỏng xong.
        CompletableFuture.runAsync(this::generateScheduledHourlyTelemetry);
    }

    /**
     * Tạo dữ liệu cho giờ vừa hoàn tất tại mốc đầu giờ thực, đồng thời bù các giờ còn thiếu của từng
     * phòng kể từ bản ghi mô phỏng cuối cùng (tối đa {@code max-catch-up-hours}).
     */
    @Scheduled(cron = "0 0 * * * *", zone = "Asia/Ho_Chi_Minh")
    public synchronized void generateScheduledHourlyTelemetry() {
        Instant currentHour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        List<RoomSimDefinition> rooms;
        try {
            rooms = currentRooms();
        } catch (RuntimeException exception) {
            LOGGER.error("Bỏ qua lượt mô phỏng {}: không lấy được số cư trú từ server",
                    currentHour, exception);
            return;
        }
        LOGGER.info("Mô phỏng điện nước giờ {} cho {} phòng", currentHour, rooms.size());
        for (RoomSimDefinition roomDef : rooms) {
            try {
                generateRoomUpTo(roomDef, currentHour);
            } catch (RuntimeException exception) {
                LOGGER.error("Mô phỏng phòng {} lỗi: {}", roomDef.roomCode(), exception.getMessage(), exception);
            }
        }
    }

    private boolean leakScenarioActive(String roomCode, Instant intervalEnd) {
        if (demoLeakRoom == null || demoLeakRoom.isBlank() || !roomCode.equalsIgnoreCase(demoLeakRoom.trim())) {
            return false;
        }
        if (demoLeakDates == null || demoLeakDates.isBlank()) {
            return true;
        }
        Set<LocalDate> dates = Arrays.stream(demoLeakDates.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(LocalDate::parse)
                .collect(Collectors.toSet());
        return dates.contains(intervalEnd.minusSeconds(3600).atZone(VN_ZONE).toLocalDate());
    }

    /**
     * Sinh các giờ còn thiếu của một phòng, từ sau bản ghi mô phỏng cuối tới {@code currentHour}.
     * Chỉ số công tơ nối tiếp từ bản ghi cuối của chính thiết bị mô phỏng này. Phòng chưa có dữ liệu
     * chỉ sinh giờ hiện tại (không seed lịch sử).
     */
    private void generateRoomUpTo(RoomSimDefinition roomDef, Instant currentHour) {
        Optional<HourlyTelemetryDocument> last =
                hourlyTelemetryRepository.findFirstByDeviceIdOrderByTimestampDesc("SIM_" + roomDef.roomCode);
        Instant start = currentHour;
        double elecMeter = roomDef.initialElecKwh;
        double waterMeter = roomDef.initialWaterM3;
        if (last.isPresent() && last.get().getTimestamp() != null) {
            if (!last.get().getTimestamp().isBefore(currentHour)) {
                return;
            }
            Instant earliest = currentHour.minus(Math.max(1, maxCatchUpHours) - 1L, ChronoUnit.HOURS);
            Instant next = last.get().getTimestamp().plus(1, ChronoUnit.HOURS);
            start = next.isAfter(earliest) ? next : earliest;
            if (last.get().getElectricity() != null && last.get().getElectricity().getEndKwh() != null) {
                elecMeter = last.get().getElectricity().getEndKwh();
            }
            if (last.get().getWater() != null && last.get().getWater().getEndM3() != null) {
                waterMeter = last.get().getWater().getEndM3();
            }
        }
        int backfilled = 0;
        for (Instant hour = start; !hour.isAfter(currentHour); hour = hour.plus(1, ChronoUnit.HOURS)) {
            boolean backfill = hour.isBefore(currentHour);
            double[] meters = generateRoomHourTelemetry(roomDef, hour, elecMeter, waterMeter, backfill);
            elecMeter = meters[0];
            waterMeter = meters[1];
            if (backfill) {
                backfilled++;
            }
        }
        if (backfilled > 0) {
            LOGGER.info("Đã bù {} giờ thiếu cho phòng {}", backfilled, roomDef.roomCode);
        }
    }

    /** Sinh một giờ và trả về chỉ số công tơ sau giờ đó {điện kWh, nước m3}. */
    private double[] generateRoomHourTelemetry(RoomSimDefinition roomDef, Instant targetTime,
            double prevElec, double prevWater, boolean backfill) {
        ZonedDateTime zdt = targetTime.atZone(VN_ZONE);

        RoomConsumptionProfile.HourUsage usage = RoomConsumptionProfile.forHour(
                roomDef.roomCode, roomDef.buildingCode, roomDef.occupantsCount, targetTime,
                leakScenarioActive(roomDef.roomCode, targetTime));

        double endElec = Math.round((prevElec + usage.electricityKwh()) * 1000.0) / 1000.0;
        double endWater = Math.round((prevWater + usage.waterM3()) * 10000.0) / 10000.0;

        ElectricityHourlyReading elec = buildElectricityDoc(roomDef, targetTime, zdt, prevElec, endElec, usage);
        WaterHourlyReading water = buildWaterDoc(roomDef, targetTime, zdt, prevWater, endWater, usage);
        electricityRepository.save(elec);
        waterRepository.save(water);
        // Báo server để đẩy WebSocket "có số liệu giờ mới" (gom theo lô, giữ giờ mới nhất của phòng).
        telemetryUpdateNotifier.record(roomDef.roomCode, targetTime);

        HourlyTelemetryDocument unified = buildUnifiedDocument(roomDef, targetTime, elec, water, usage, backfill);
        if (!hourlyTelemetryRepository.existsById(unified.getId())) {
            hourlyTelemetryRepository.save(unified);
            if (!backfill) {
                // Giờ bù là quá khứ: không phát cảnh báo hồi tố cho BQL.
                telemetryRiskEvaluator.evaluateTelemetryRisk(unified);
            }
        }
        return new double[] {endElec, endWater};
    }

    private HourlyTelemetryDocument buildUnifiedDocument(
            RoomSimDefinition roomDef,
            Instant targetTime,
            ElectricityHourlyReading elec,
            WaterHourlyReading water,
            RoomConsumptionProfile.HourUsage usage,
            boolean backfill) {
        String hourKey = targetTime.atZone(VN_ZONE).format(HOUR_FORMATTER);
        var em = elec.getMetrics();
        var wm = water.getMetrics();
        return HourlyTelemetryDocument.builder()
                .id("SIM_" + roomDef.roomCode + "_" + hourKey)
                .deviceId("SIM_" + roomDef.roomCode)
                .roomCode(roomDef.roomCode)
                .buildingCode(roomDef.buildingCode)
                .floor(roomDef.floor)
                .occupantsCount(roomDef.occupantsCount)
                .occupancyAsOf(roomDef.occupancyAsOf)
                .simulationScenarioId(usage.leakActive() ? "DEMO_LEAK" : "NORMAL")
                .dataSource("SIMULATED")
                .timestamp(targetTime)
                .hourKey(hourKey)
                .schemaVersion("1.0.0")
                .intervalStart(targetTime.minus(1, ChronoUnit.HOURS))
                .intervalEnd(targetTime)
                .receivedAt(Instant.now())
                .firmwareVersion("simulator-" + RoomConsumptionProfile.PROFILE_VERSION)
                .activeSeconds((long) usage.waterActiveSeconds())
                .sampleCount(60)
                .sensorReadOk(true)
                .isBackfill(backfill)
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
                        .activeMinutes(usage.waterActiveMinutes())
                        .activeSeconds((long) usage.waterActiveSeconds())
                        .avgFlowRateLpm(wm.getAvgFlowRateLpm())
                        .peakFlowRateLpm(wm.getPeakFlowRateLpm())
                        .build())
                .riskProcessing(HourlyTelemetryDocument.RiskProcessingData.builder()
                        .status(backfill ? "PROCESSED" : "PENDING")
                        .attemptCount(0)
                        .nextAttemptAt(backfill ? null : Instant.now())
                        .processedAt(backfill ? Instant.now() : null)
                        .incidentCreated(false)
                        .reasons(backfill
                                ? List.of("Bù giờ mô phỏng bị thiếu; không phát cảnh báo hồi tố")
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
            RoomConsumptionProfile.HourUsage usage) {
        String elecId = "elec_" + roomDef.roomCode.toLowerCase() + "_" + zdt.format(HOUR_FORMATTER);
        AnomalyMeta elecLabel = AnomalyMeta.builder()
                .status("NORMAL")
                .riskScore(0.0)
                .note(roomDef.occupantsCount > 0 ? "Tiêu thụ bình thường" : "Phòng trống - điện chờ mức thấp")
                .build();

        return ElectricityHourlyReading.builder()
                .id(elecId)
                .deviceId("SIM_" + roomDef.roomCode)
                .recordedAt(targetTime)
                .room(roomSnapshot(roomDef))
                .metrics(ElectricityHourlyReading.ElectricityMetrics.builder()
                        .startKwh(startElec)
                        .endKwh(endElec)
                        .consumptionKwh(usage.electricityKwh())
                        .peakPowerW(usage.peakPowerW())
                        .avgPowerW(usage.avgPowerW())
                        .minVoltageV(usage.minVoltageV())
                        .avgVoltageV(usage.avgVoltageV())
                        .maxCurrentA(usage.maxCurrentA())
                        .build())
                .context(timeContext(zdt))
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
            RoomConsumptionProfile.HourUsage usage) {
        String waterId = "water_" + roomDef.roomCode.toLowerCase() + "_" + zdt.format(HOUR_FORMATTER);
        int startHour = zdt.minusHours(1).getHour();
        AnomalyMeta waterLabel;
        if (usage.leakActive()) {
            waterLabel = AnomalyMeta.builder()
                    .status("LEAK_SUSPECTED")
                    .riskScore(0.92)
                    .note(String.format("Kịch bản demo rò rỉ: nước chảy %.0f phút lúc %dh (%.1f lít)",
                            usage.waterActiveMinutes(), startHour, usage.waterLiters()))
                    .build();
        } else {
            waterLabel = AnomalyMeta.builder()
                    .status("NORMAL")
                    .riskScore(0.0)
                    .note(usage.waterLiters() > 0 ? "Lưu lượng nước sinh hoạt bình thường"
                            : roomDef.occupantsCount > 0 ? "Không dùng nước trong giờ này"
                            : "Phòng trống - Không phát sinh dùng nước")
                    .build();
        }

        return WaterHourlyReading.builder()
                .id(waterId)
                .deviceId("SIM_" + roomDef.roomCode)
                .recordedAt(targetTime)
                .room(roomSnapshot(roomDef))
                .metrics(WaterHourlyReading.WaterMetrics.builder()
                        .startM3(startWater)
                        .endM3(endWater)
                        .consumptionM3(usage.waterM3())
                        .consumptionLiters(usage.waterLiters())
                        .activeMinutes((int) Math.round(usage.waterActiveMinutes()))
                        .avgFlowRateLpm(usage.avgFlowRateLpm())
                        .peakFlowRateLpm(usage.peakFlowRateLpm())
                        .build())
                .context(timeContext(zdt))
                .aiLabel(waterLabel)
                .createdAt(Instant.now())
                .build();
    }

    private static TimeContext timeContext(ZonedDateTime zdt) {
        return TimeContext.builder()
                .hourOfDay(zdt.getHour())
                .dayOfWeek(zdt.getDayOfWeek().getValue())
                .isWeekend(zdt.getDayOfWeek().getValue() >= 6)
                .build();
    }

    private static RoomSnapshot roomSnapshot(RoomSimDefinition roomDef) {
        return RoomSnapshot.builder()
                .roomId("room-" + roomDef.roomCode.toLowerCase())
                .roomCode(roomDef.roomCode)
                .buildingCode(roomDef.buildingCode)
                .floor(roomDef.floor)
                .occupantsCount(roomDef.occupantsCount)
                .build();
    }
}
