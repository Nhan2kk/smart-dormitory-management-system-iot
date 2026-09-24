package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.models.AnomalyMeta;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.RoomSnapshot;
import fit.se.smartdormitorymanagementsystemiot.models.TimeContext;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RoomTelemetrySimulationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoomTelemetrySimulationService.class);
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private final Random random = new Random();

    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;

    public RoomTelemetrySimulationService(
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository) {
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
    }

    public record RoomSimDefinition(
            String roomCode,
            String buildingCode,
            int floor,
            int occupantsCount,
            boolean isOccupied,
            boolean hasLeakAnomaly,
            double initialElecKwh,
            double initialWaterM3
    ) {}

    // Danh sách các phòng chuẩn KTX (Khớp với CSDL seed_facilities.sql - Tổng 30 phòng)
    public static final List<RoomSimDefinition> SIMULATED_ROOMS = List.of(
            // Tòa A: A101 là phần cứng ESP32 thật, 11 phòng còn lại mô phỏng
            new RoomSimDefinition("A102", "A", 1, 4, true,  false, 115.0, 14.5),
            new RoomSimDefinition("A103", "A", 1, 2, true,  false, 82.0,  9.2),
            new RoomSimDefinition("A104", "A", 1, 0, false, false, 40.0,  5.0),
            new RoomSimDefinition("A201", "A", 2, 0, false, false, 45.0,  5.0), // Phòng trống
            new RoomSimDefinition("A202", "A", 2, 0, false, false, 38.0,  4.2), // Đang bảo trì điện
            new RoomSimDefinition("A203", "A", 2, 4, true,  false, 110.0, 13.8),
            new RoomSimDefinition("A204", "A", 2, 2, true,  false, 78.0,  8.6),
            new RoomSimDefinition("A205", "A", 2, 4, true,  true,  130.0, 16.0), // Demo cảnh báo rò rỉ nước đêm
            new RoomSimDefinition("A301", "A", 3, 4, true,  false, 105.0, 13.0),
            new RoomSimDefinition("A302", "A", 3, 0, false, false, 35.0,  4.0),
            new RoomSimDefinition("A303", "A", 3, 6, true,  false, 175.0, 21.0),

            // Tòa B (10 phòng)
            new RoomSimDefinition("B101", "B", 1, 0, false, false, 50.0,  6.0), // Phòng trống
            new RoomSimDefinition("B102", "B", 1, 0, false, false, 48.0,  5.8), // Phòng trống
            new RoomSimDefinition("B103", "B", 1, 4, true,  false, 112.0, 14.0),
            new RoomSimDefinition("B104", "B", 1, 2, true,  false, 80.0,  9.5),
            new RoomSimDefinition("B201", "B", 2, 4, true,  false, 105.0, 13.0),
            new RoomSimDefinition("B202", "B", 2, 6, true,  false, 165.0, 20.5), // Phòng 6 người
            new RoomSimDefinition("B203", "B", 2, 0, false, false, 42.0,  5.2),
            new RoomSimDefinition("B204", "B", 2, 0, false, false, 36.0,  4.5), // Đang bảo trì nước
            new RoomSimDefinition("B301", "B", 3, 4, true,  false, 108.0, 13.5),
            new RoomSimDefinition("B302", "B", 3, 6, true,  false, 170.0, 21.5),

            // Tòa C (8 phòng)
            new RoomSimDefinition("C101", "C", 1, 0, false, false, 32.0,  3.8), // Phòng trống
            new RoomSimDefinition("C102", "C", 1, 4, true,  false, 118.0, 14.8),
            new RoomSimDefinition("C201", "C", 2, 0, false, false, 30.0,  3.5),
            new RoomSimDefinition("C202", "C", 2, 4, true,  false, 102.0, 12.8),
            new RoomSimDefinition("C203", "C", 2, 2, true,  false, 76.0,  8.9),
            new RoomSimDefinition("C301", "C", 3, 4, true,  false, 98.0,  12.0),
            new RoomSimDefinition("C302", "C", 3, 4, true,  false, 102.0, 12.6),
            new RoomSimDefinition("C303", "C", 3, 0, false, false, 45.0,  5.5)
    );

    @PostConstruct
    public void initSimulatedData() {
        // Chạy bất đồng bộ trong background thread để Spring Boot khởi động xong và vượt qua Docker health check ngay lập tức
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                long currentCount = electricityRepository.count();
                if (currentCount >= 50) {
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

    /**
     * Tự động chạy mỗi đầu giờ (phút thứ 2) để sinh số liệu giờ vừa qua cho các phòng mô phỏng
     */
    @Scheduled(cron = "0 2 * * * *")
    public void generateScheduledHourlyTelemetry() {
        LOGGER.info("Cron: Tự động cập nhật chỉ số điện nước theo giờ cho các phòng KTX...");
        Instant currentHour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        for (RoomSimDefinition roomDef : SIMULATED_ROOMS) {
            generateRoomHourTelemetry(roomDef, currentHour);
        }
    }

    /**
     * Nạp lịch sử nhiều giờ về trước dạng Batch bulk insert vào MongoDB
     */
    public synchronized int seedPastHoursData(int hoursBack) {
        Instant nowHour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        List<ElectricityHourlyReading> elecBatch = new ArrayList<>();
        List<WaterHourlyReading> waterBatch = new ArrayList<>();

        for (RoomSimDefinition roomDef : SIMULATED_ROOMS) {
            double runningElecKwh = roomDef.initialElecKwh;
            double runningWaterM3 = roomDef.initialWaterM3;

            for (int i = hoursBack; i >= 0; i--) {
                Instant targetTime = nowHour.minus(i, ChronoUnit.HOURS);
                ZonedDateTime zdt = targetTime.atZone(VN_ZONE);
                int hourOfDay = zdt.getHour();

                double hourElecKwh = 0.0;
                double hourWaterM3 = 0.0;

                if (roomDef.isOccupied) {
                    hourElecKwh = calculateOccupiedElectricity(hourOfDay, roomDef.occupantsCount);
                    hourWaterM3 = calculateOccupiedWater(hourOfDay, roomDef.occupantsCount, roomDef.hasLeakAnomaly);
                }

                double startElec = runningElecKwh;
                runningElecKwh = Math.round((runningElecKwh + hourElecKwh) * 1000.0) / 1000.0;
                double endElec = runningElecKwh;

                double startWater = runningWaterM3;
                runningWaterM3 = Math.round((runningWaterM3 + hourWaterM3) * 10000.0) / 10000.0;
                double endWater = runningWaterM3;

                elecBatch.add(buildElectricityDoc(roomDef, targetTime, zdt, startElec, endElec, hourElecKwh));
                waterBatch.add(buildWaterDoc(roomDef, targetTime, zdt, startWater, endWater, hourWaterM3));
            }
        }

        if (!elecBatch.isEmpty()) {
            electricityRepository.saveAll(elecBatch);
        }
        if (!waterBatch.isEmpty()) {
            waterRepository.saveAll(waterBatch);
        }

        int totalGenerated = elecBatch.size();
        LOGGER.info("Đã hoàn tất nạp {} bản ghi telemetry mô phỏng dạng batch cho {} phòng KTX.", totalGenerated, SIMULATED_ROOMS.size());
        return totalGenerated;
    }

    private void generateRoomHourTelemetry(RoomSimDefinition roomDef, Instant targetTime) {
        ZonedDateTime zdt = targetTime.atZone(VN_ZONE);
        int hourOfDay = zdt.getHour();

        double prevElec = electricityRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomDef.roomCode)
                .map(r -> r.getMetrics().getEndKwh())
                .orElse(roomDef.initialElecKwh);

        double prevWater = waterRepository.findFirstByRoom_RoomCodeOrderByRecordedAtDesc(roomDef.roomCode)
                .map(r -> r.getMetrics().getEndM3())
                .orElse(roomDef.initialWaterM3);

        double hourElecKwh = 0.0;
        double hourWaterM3 = 0.0;

        if (roomDef.isOccupied) {
            hourElecKwh = calculateOccupiedElectricity(hourOfDay, roomDef.occupantsCount);
            hourWaterM3 = calculateOccupiedWater(hourOfDay, roomDef.occupantsCount, roomDef.hasLeakAnomaly);
        }

        double endElec = Math.round((prevElec + hourElecKwh) * 1000.0) / 1000.0;
        double endWater = Math.round((prevWater + hourWaterM3) * 10000.0) / 10000.0;

        electricityRepository.save(buildElectricityDoc(roomDef, targetTime, zdt, prevElec, endElec, hourElecKwh));
        waterRepository.save(buildWaterDoc(roomDef, targetTime, zdt, prevWater, endWater, hourWaterM3));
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
                .note(roomDef.isOccupied ? "Tiêu thụ bình thường" : "Phòng trống - Không tiêu thụ điện")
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
        String waterId = "water_" + roomDef.roomCode.toLowerCase() + "_" + timeStr;

        double consLiters = Math.round(consWaterM3 * 1000.0 * 10.0) / 10.0;
        int activeMins = 0;
        double flowRateLpm = 0.0;
        AnomalyMeta waterLabel;

        if (roomDef.hasLeakAnomaly && hourOfDay >= 2 && hourOfDay <= 4) {
            activeMins = 48;
            flowRateLpm = 0.8;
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

    private double calculateOccupiedElectricity(int hour, int occupants) {
        double perPersonKwh;
        if (hour >= 0 && hour <= 5) {
            // Đêm ngủ: quạt/sạc điện thoại
            perPersonKwh = 0.02 + (random.nextDouble() * 0.01);
        } else if (hour >= 6 && hour <= 8) {
            // Sáng dậy: đèn, quạt, bình siêu tốc
            perPersonKwh = 0.07 + (random.nextDouble() * 0.03);
        } else if (hour >= 9 && hour <= 16) {
            // Giờ học trên trường: chỉ có tải chờ
            perPersonKwh = 0.015 + (random.nextDouble() * 0.01);
        } else {
            // Chiều tối (17h - 23h): cao điểm sinh hoạt, laptop, quạt, đèn học, nấu ăn
            perPersonKwh = 0.14 + (random.nextDouble() * 0.05);
        }
        return Math.max(0.005, Math.round(perPersonKwh * occupants * 1000.0) / 1000.0);
    }

    private double calculateOccupiedWater(int hour, int occupants, boolean hasLeak) {
        if (hasLeak && hour >= 2 && hour <= 4) {
            // Rò rỉ nước đêm 2h-4h sáng (~38 lít)
            return 0.038;
        }

        double perPersonLiters;
        if (hour >= 0 && hour <= 5) {
            perPersonLiters = 0.0;
        } else if (hour >= 6 && hour <= 8) {
            // Đánh răng, rửa mặt, tắm sáng
            perPersonLiters = 10.0 + (random.nextDouble() * 4.0);
        } else if (hour >= 9 && hour <= 16) {
            // Vắng phòng, thỉnh thoảng có bạn về uống nước/rửa tay
            perPersonLiters = random.nextDouble() < 0.3 ? (1.5 + random.nextDouble()) : 0.0;
        } else {
            // Chiều tối: tắm giặt, nấu ăn, rửa chén
            perPersonLiters = 18.0 + (random.nextDouble() * 6.0);
        }

        double totalLiters = perPersonLiters * occupants;
        return Math.round((totalLiters / 1000.0) * 10000.0) / 10000.0;
    }
}
