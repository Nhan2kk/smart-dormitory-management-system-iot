package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.dto.UtilityIntervalRequest;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Số liệu điện nước của một kỳ chốt (khoảng tròn giờ {@code (from, to]}) cho Backend tính hóa đơn.
 *
 * <p>Điện tính theo chỉ số công tơ cộng dồn nên giờ bị thiếu (ESP32 mất điện/mất mạng) không làm thiếu
 * kWh; nước chỉ cộng các giờ có số đo. Kỳ không có số đo điện nào vẫn chốt được (0 kWh) khi thiết bị đã
 * hoạt động lại sau kỳ: phần dùng trong lúc mất kết nối được tính vào kỳ sau qua chênh lệch chỉ số.
 */
@Service
public class UtilityIntervalUsageService {
    private final ElectricityHourlyReadingRepository electricityRepository;
    private final WaterHourlyReadingRepository waterRepository;

    public UtilityIntervalUsageService(
            ElectricityHourlyReadingRepository electricityRepository,
            WaterHourlyReadingRepository waterRepository) {
        this.electricityRepository = electricityRepository;
        this.waterRepository = waterRepository;
    }

    /** Khoảng chốt phải tròn giờ, không ở tương lai và tối đa 366 ngày. */
    public boolean isValidInterval(UtilityIntervalRequest request) {
        return request.from().isBefore(request.to()) && !request.to().isAfter(Instant.now())
                && Duration.between(request.from(), request.to()).toDays() <= 366
                && request.from().getEpochSecond() % 3600 == 0 && request.from().getNano() == 0
                && request.to().getEpochSecond() % 3600 == 0 && request.to().getNano() == 0;
    }

    public Map<String, Object> intervalUsage(UtilityIntervalRequest request) {
        String code = request.roomCode().trim().toUpperCase(Locale.ROOT);
        // Bản ghi giờ đóng dấu ở cuối giờ: kỳ (from, to] gồm bản ghi lúc to, không gồm bản ghi lúc from.
        Instant lower = request.from().plusMillis(1);
        Instant upper = request.to().plusMillis(1);
        var electricity = electricityRepository.findMonthlyReadings(code, lower, upper);
        var water = waterRepository.findMonthlyReadings(code, lower, upper);
        var electricBaseline = electricityRepository
                .findFirstByRoom_RoomCodeAndRecordedAtLessThanOrderByRecordedAtDesc(code, lower);
        var waterBaseline = waterRepository
                .findFirstByRoom_RoomCodeAndRecordedAtLessThanOrderByRecordedAtDesc(code, lower);

        var e = UtilityMeterSettlement.settle(
                electricity.stream().filter(r -> r.getMetrics() != null).toList(),
                electricBaseline.filter(r -> r.getMetrics() != null),
                request.from(), request.to(), true,
                ElectricityHourlyReading::getRecordedAt,
                r -> r.getMetrics().getStartKwh(), r -> r.getMetrics().getEndKwh(),
                r -> r.getMetrics().getConsumptionKwh());
        var w = UtilityMeterSettlement.settle(
                water.stream().filter(r -> r.getMetrics() != null).toList(),
                waterBaseline.filter(r -> r.getMetrics() != null),
                request.from(), request.to(), false,
                WaterHourlyReading::getRecordedAt,
                r -> r.getMetrics().getStartM3(), r -> r.getMetrics().getEndM3(),
                r -> r.getMetrics().getConsumptionM3());

        boolean deferred = !e.billable() && electricBaseline.isPresent()
                && electricityRepository.existsByRoom_RoomCodeAndRecordedAtGreaterThan(code, request.to());
        boolean fullCoverage = UtilityIntervalCoverage.complete(electricity, request.from(), request.to(),
                ElectricityHourlyReading::getRecordedAt,
                r -> r.getMetrics() == null ? Double.NaN : r.getMetrics().getStartKwh(),
                r -> r.getMetrics() == null ? Double.NaN : r.getMetrics().getEndKwh(),
                r -> r.getMetrics() == null ? Double.NaN : r.getMetrics().getConsumptionKwh());

        var result = new LinkedHashMap<String, Object>();
        result.put("roomCode", code);
        result.put("from", request.from());
        result.put("to", request.to());
        result.put("expectedHours", e.expectedHours());
        result.put("electricityHours", electricity.size());
        result.put("waterHours", water.size());
        // complete = đủ dữ liệu để chốt (tên trường giữ nguyên cho Backend).
        result.put("complete", e.billable() || deferred);
        result.put("fullCoverage", fullCoverage);
        result.put("electricityKwh", e.consumption());
        result.put("waterM3", w.consumption());
        if (e.billable()) {
            result.put("electricityStartKwh", e.startMeter());
            result.put("electricityEndKwh", e.endMeter());
        }
        if (w.billable()) {
            result.put("waterStartM3", w.startMeter());
            result.put("waterEndM3", w.endMeter());
        }
        result.put("electricityMissingHours", e.missingHours());
        result.put("electricityGapKwh", e.gapUsage());
        result.put("electricityMeterResets", e.meterResets());
        result.put("waterMissingHours", w.missingHours());
        result.put("deferredToNextPeriod", deferred);
        result.put("electricityReadingIds", electricity.stream().map(ElectricityHourlyReading::getId).toList());
        result.put("waterReadingIds", water.stream().map(WaterHourlyReading::getId).toList());
        return result;
    }
}
