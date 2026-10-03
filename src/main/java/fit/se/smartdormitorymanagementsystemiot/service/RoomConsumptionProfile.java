package fit.se.smartdormitorymanagementsystemiot.service;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * Mô phỏng điện nước theo giờ cho phòng KTX không có thiết bị đo (profile v2).
 *
 * <p>Tiêu thụ phòng = nền (luôn có) + dùng chung (khi có người trong phòng)
 * + phần cá nhân của từng sinh viên đang có mặt. Mỗi chỗ ở (slot) có hệ số thói quen riêng,
 * hiện diện phụ thuộc loại ngày (học, cuối tuần, lễ, thi) và giờ trong ngày. Nước sinh theo sự kiện
 * (tắm, xả bồn cầu, rửa, giặt, dọn phòng) nên số phút chảy và lưu lượng nhất quán với số lít.
 * Kết quả tái lập được theo (phòng, slot, ngày, giờ). Các tham số là giả định mô phỏng,
 * không phải định mức thực đo; phải giữ đồng bộ với {@code app/modules/anomaly/training/profile.py} của AI service.
 */
public final class RoomConsumptionProfile {
    public static final String PROFILE_VERSION = "2.0.0";
    public static final double NORMAL_PEAK_LIMIT_W = 1850.0;
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    public enum DayType { STUDY, WEEKEND, HOLIDAY, EXAM }

    // Xác suất sinh viên ở KTX trong ngày theo loại ngày.
    private static final Map<DayType, Double> P_DAY = Map.of(
            DayType.STUDY, .93, DayType.WEEKEND, .72, DayType.HOLIDAY, .22, DayType.EXAM, .97);
    // Xác suất đang ở trong phòng theo giờ (khi đã ở KTX trong ngày).
    private static final double[] P_HOUR_STUDY = {
        .97, .97, .97, .97, .97, .97, .95, .70, .40, .30, .30, .35,
        .55, .50, .30, .30, .35, .60, .80, .88, .88, .88, .88, .95
    };
    private static final double[] P_HOUR_OFF = {
        .97, .97, .97, .97, .97, .97, .90, .85, .65, .65, .65, .65,
        .70, .70, .60, .60, .60, .65, .75, .80, .80, .80, .90, .95
    };

    // Điện: phần cá nhân (quạt, laptop, sạc, đèn bàn) và phần dùng chung (đèn trần, WC, quạt hút).
    private static final double PERSONAL_DAILY_KWH = 1.3;
    private static final double SHARED_DAILY_MIN_KWH = .5;
    private static final double SHARED_DAILY_MAX_KWH = .9;
    private static final double BASE_MIN_W = 1.0;
    private static final double BASE_MAX_W = 5.0;
    private static final double PERSONAL_NOISE_SIGMA = .35;
    private static final double SHARED_NOISE_SIGMA = .20;
    private static final double[] W_PERSONAL_STUDY = normalize(new double[] {
        .045, .045, .045, .045, .045, .045, .030, .040, .025, .020, .020, .020,
        .035, .030, .020, .020, .020, .035, .050, .070, .080, .080, .085, .050
    });
    private static final double[] W_PERSONAL_OFF = normalize(boostDaytime(W_PERSONAL_STUDY, 1.8));
    private static final double[] W_SHARED = normalize(new double[] {
        .05, 0, 0, 0, 0, 0, .06, .04, 0, 0, 0, 0,
        0, 0, 0, 0, 0, .05, .12, .15, .15, .15, .13, .10
    });

    // Nước: lượng (L) và lưu lượng (L/phút) của từng loại sự kiện.
    private record WaterEvent(double minLiters, double maxLiters, double minFlow, double maxFlow) {}
    private static final WaterEvent SHOWER = new WaterEvent(35, 60, 6, 9);
    private static final WaterEvent TOILET = new WaterEvent(6, 6, 6, 6);
    private static final WaterEvent SINK = new WaterEvent(1, 4, 4, 6);
    private static final WaterEvent LAUNDRY = new WaterEvent(15, 35, 5, 7);
    private static final WaterEvent CLEANING = new WaterEvent(10, 25, 5, 8);
    private static final double SHOWERS_PER_DAY = 1.0;
    private static final double TOILET_PER_DAY = 5.0;
    private static final double SINK_PER_DAY = 6.0;
    private static final double LAUNDRY_PER_DAY = 2.5 / 7.0;
    private static final double OCCUPIED_CLEANING_PER_DAY = 1.5 / 7.0;
    private static final double EMPTY_CLEANING_PER_WEEKDAY = 1.0 / 5.0;

    private static final Set<MonthDay> PUBLIC_HOLIDAYS = Set.of(
            MonthDay.of(1, 1), MonthDay.of(4, 30), MonthDay.of(5, 1), MonthDay.of(9, 2));
    private static final Map<Integer, LocalDate> LUNAR_NEW_YEAR = Map.of(
            2025, LocalDate.of(2025, 1, 29),
            2026, LocalDate.of(2026, 2, 17),
            2027, LocalDate.of(2027, 2, 6),
            2028, LocalDate.of(2028, 1, 26));

    private RoomConsumptionProfile() {}

    public record HourUsage(
            double electricityKwh,
            double avgPowerW,
            double peakPowerW,
            double minVoltageV,
            double avgVoltageV,
            double maxCurrentA,
            double waterLiters,
            int waterActiveSeconds,
            double avgFlowRateLpm,
            double peakFlowRateLpm,
            int presentResidents,
            boolean leakActive) {

        public double waterM3() {
            return round(waterLiters / 1000.0, 4);
        }

        public double waterActiveMinutes() {
            return round(waterActiveSeconds / 60.0, 1);
        }
    }

    /**
     * Tính tiêu thụ của giờ kết thúc tại {@code intervalEnd}. Giờ sinh hoạt là giờ VN của đầu khoảng đo.
     *
     * @param occupants số sinh viên đang cư trú (đã nhận phòng) của phòng
     * @param leakScenario bật kịch bản rò rỉ nước ban đêm (01h–05h) cho giờ này
     */
    public static HourUsage forHour(String roomCode, String buildingCode, int occupants,
            Instant intervalEnd, boolean leakScenario) {
        if (occupants < 0) {
            throw new IllegalArgumentException("occupants must be nonnegative");
        }
        ZonedDateTime start = intervalEnd.minusSeconds(3600).atZone(VN_ZONE);
        LocalDate date = start.toLocalDate();
        int hour = start.getHour();
        DayType dayType = dayType(date);
        String room = roomCode.toUpperCase();

        // 1. Ai đang ở trong phòng giờ này.
        double pHour = (dayType == DayType.STUDY || dayType == DayType.EXAM ? P_HOUR_STUDY : P_HOUR_OFF)[hour];
        boolean[] present = new boolean[occupants];
        int presentCount = 0;
        for (int slot = 0; slot < occupants; slot++) {
            boolean inDorm = rng(room, slot, date, "day").nextDouble() < P_DAY.get(dayType);
            present[slot] = inDorm && rng(room, slot, date, hour, "hour").nextDouble() < pHour;
            if (present[slot]) {
                presentCount++;
            }
        }

        // 2. Điện.
        SplittableRandom hourRandom = rng(room, date, hour, "electricity");
        double baseW = BASE_MIN_W + (BASE_MAX_W - BASE_MIN_W) * rng(room, "base").nextDouble();
        double wh = baseW * (0.8 + 0.4 * hourRandom.nextDouble());
        double season = electricitySeasonFactor(date);
        if (presentCount > 0) {
            double sharedDaily = SHARED_DAILY_MIN_KWH
                    + (SHARED_DAILY_MAX_KWH - SHARED_DAILY_MIN_KWH) * rng(room, date, "shared").nextDouble();
            wh += sharedDaily * 1000.0 * W_SHARED[hour] * season * logNormal(hourRandom, SHARED_NOISE_SIGMA);
        }
        double[] personalWeights = dayType == DayType.STUDY || dayType == DayType.EXAM
                ? W_PERSONAL_STUDY : W_PERSONAL_OFF;
        for (int slot = 0; slot < occupants; slot++) {
            if (present[slot]) {
                wh += PERSONAL_DAILY_KWH * 1000.0 * habit(room, slot, date) * share(occupants) * season
                        * personalWeights[hour] / pHour
                        * logNormal(rng(room, slot, date, hour, "personal"), PERSONAL_NOISE_SIGMA);
            }
        }
        double avgPowerW = wh;
        double peakPowerW = avgPowerW * (1.1 + 0.3 * hourRandom.nextDouble());
        if (presentCount > 0 && ((hour >= 6 && hour <= 8) || (hour >= 19 && hour <= 22))) {
            for (int i = 0; i < presentCount; i++) {
                // Máy sấy tóc: tối đa một thiết bị công suất lớn, giữ đỉnh dưới ngưỡng cảnh báo.
                if (hourRandom.nextDouble() < .05) {
                    double dryerW = 700 + 200 * hourRandom.nextDouble();
                    if (avgPowerW * 1.25 + dryerW <= NORMAL_PEAK_LIMIT_W) {
                        peakPowerW = Math.max(peakPowerW, avgPowerW * 1.1 + dryerW);
                    }
                    break;
                }
            }
        }
        // Dữ liệu bình thường không vượt ngưỡng quá tải; quá tải là kịch bản bất thường riêng.
        peakPowerW = Math.max(avgPowerW * 1.05, Math.min(peakPowerW, NORMAL_PEAK_LIMIT_W));
        double[] voltage = voltage(buildingCode, date, hour);
        double maxCurrentA = peakPowerW / voltage[0];

        // 3. Nước theo sự kiện.
        SplittableRandom waterRandom = rng(room, date, hour, "water");
        double[] water = new double[3]; // lít, giây chảy, lưu lượng đỉnh
        boolean weekendLike = dayType != DayType.STUDY && dayType != DayType.EXAM;
        double showerRate = SHOWERS_PER_DAY * (isHotSeason(date) ? 1.25 : 1.0);
        for (int slot = 0; slot < occupants; slot++) {
            if (!present[slot]) {
                continue;
            }
            SplittableRandom r = rng(room, slot, date, hour, "water-events");
            double showerShare = hour >= 6 && hour <= 8 ? .4 / 3 : hour >= 18 && hour <= 22 ? .6 / 5 : 0;
            addEvents(water, r, SHOWER, showerRate * showerShare / pHour);
            double toiletShare = hour <= 5 ? .3 / TOILET_PER_DAY / 6 : (1 - .3 / TOILET_PER_DAY) / 18;
            addEvents(water, r, TOILET, TOILET_PER_DAY * toiletShare / pHour);
            addEvents(water, r, SINK, hour >= 6 ? SINK_PER_DAY / 18 / pHour : 0);
            boolean laundryHour = (hour >= 18 && hour <= 21) || (weekendLike && hour >= 8 && hour <= 11);
            addEvents(water, r, LAUNDRY, laundryHour ? LAUNDRY_PER_DAY / (weekendLike ? 8 : 4) / pHour : 0);
        }
        boolean cleaningHour = (hour >= 8 && hour <= 10) || hour == 16 || hour == 17;
        if (presentCount > 0 && cleaningHour) {
            addEvents(water, waterRandom, CLEANING, OCCUPIED_CLEANING_PER_DAY / 5);
        } else if (occupants == 0 && dayType != DayType.WEEKEND && hour >= 8 && hour <= 10) {
            // Phòng trống: nhân viên dọn khoảng 1 lần/tuần vào giờ hành chính.
            addEvents(water, waterRandom, CLEANING, EMPTY_CLEANING_PER_WEEKDAY / 3);
        }

        boolean leakActive = leakScenario && hour >= 1 && hour <= 4;
        if (leakActive) {
            SplittableRandom r = rng(room, date, hour, "leak");
            double minutes = 45 + 15 * r.nextDouble();
            double flow = .3 + 1.2 * r.nextDouble();
            water[0] += minutes * flow;
            water[1] = Math.max(water[1], minutes * 60);
            water[2] = Math.max(water[2], flow);
        }
        int activeSeconds = (int) Math.min(3600, Math.round(water[1]));
        double liters = water[0];
        double avgFlow = activeSeconds > 0 ? liters / (activeSeconds / 60.0) : 0.0;
        double peakFlow = Math.max(water[2], avgFlow);

        return new HourUsage(
                round(wh / 1000.0, 3),
                round(avgPowerW, 1),
                round(peakPowerW, 1),
                round(voltage[0], 1),
                round(voltage[1], 1),
                round(maxCurrentA, 2),
                round(liters, 1),
                activeSeconds,
                round(avgFlow, 2),
                round(peakFlow, 2),
                presentCount,
                leakActive);
    }

    public static DayType dayType(LocalDate date) {
        LocalDate tet = LUNAR_NEW_YEAR.get(date.getYear());
        LocalDate nextTet = LUNAR_NEW_YEAR.get(date.getYear() + 1);
        boolean tetBreak = (tet != null && !date.isBefore(tet.minusDays(5)) && !date.isAfter(tet.plusDays(5)))
                || (nextTet != null && !date.isBefore(nextTet.minusDays(5)));
        boolean summerBreak = !date.isBefore(LocalDate.of(date.getYear(), 7, 1))
                && !date.isAfter(LocalDate.of(date.getYear(), 8, 20));
        if (tetBreak || summerBreak || PUBLIC_HOLIDAYS.contains(MonthDay.from(date))) {
            return DayType.HOLIDAY;
        }
        MonthDay day = MonthDay.from(date);
        boolean exam = !day.isBefore(MonthDay.of(12, 15)) || !day.isAfter(MonthDay.of(1, 10))
                || (!day.isBefore(MonthDay.of(5, 25)) && !day.isAfter(MonthDay.of(6, 20)));
        if (exam) {
            return DayType.EXAM;
        }
        DayOfWeek dow = date.getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY ? DayType.WEEKEND : DayType.STUDY;
    }

    /** Hệ số dùng chung: phòng đông chia quạt/đèn nên mức tiêu thụ mỗi người giảm. */
    static double share(int occupants) {
        return Math.max(.75, 1 - .04 * (occupants - 1));
    }

    private static double habit(String room, int slot, LocalDate date) {
        int semester = date.getYear() * 2 + (date.getMonthValue() >= 8 ? 1 : 0);
        return 0.7 + 0.6 * rng(room, slot, semester, "habit").nextDouble();
    }

    private static double electricitySeasonFactor(LocalDate date) {
        int month = date.getMonthValue();
        if (month >= 4 && month <= 6) return 1.20;
        if (month >= 7 && month <= 9) return 1.10;
        if (month == 12 || month == 1) return 0.92;
        return 1.0;
    }

    private static boolean isHotSeason(LocalDate date) {
        return date.getMonthValue() >= 4 && date.getMonthValue() <= 9;
    }

    /** Điện áp lưới theo tòa: không phụ thuộc số người, tụt nhẹ giờ cao điểm tối. */
    private static double[] voltage(String buildingCode, LocalDate date, int hour) {
        String building = buildingCode == null ? "" : buildingCode.toUpperCase();
        double drift = rng(building, date, "voltage-day").nextGaussian() * 1.2;
        SplittableRandom r = rng(building, date, hour, "voltage");
        double avg = 225.0 + drift + r.nextGaussian() - (hour >= 19 && hour <= 21 ? 4.0 : 0.0);
        double min = avg - (1.0 + 3.0 * r.nextDouble());
        return new double[] {min, avg};
    }

    private static void addEvents(double[] water, SplittableRandom r, WaterEvent event, double lambda) {
        int count = poisson(r, lambda);
        for (int i = 0; i < count; i++) {
            double liters = event.minLiters() + (event.maxLiters() - event.minLiters()) * r.nextDouble();
            double flow = event.minFlow() + (event.maxFlow() - event.minFlow()) * r.nextDouble();
            water[0] += liters;
            water[1] += liters / flow * 60.0;
            water[2] = Math.max(water[2], flow);
        }
    }

    private static int poisson(SplittableRandom r, double lambda) {
        if (lambda <= 0) {
            return 0;
        }
        double limit = Math.exp(-lambda);
        double product = r.nextDouble();
        int count = 0;
        while (product > limit) {
            count++;
            product *= r.nextDouble();
        }
        return count;
    }

    private static double logNormal(SplittableRandom r, double sigma) {
        return Math.exp(sigma * r.nextGaussian() - sigma * sigma / 2);
    }

    private static SplittableRandom rng(Object... parts) {
        long seed = 1125899906842597L;
        for (Object part : parts) {
            seed = 31 * seed + part.hashCode();
        }
        // SplitMix64 finalizer để các seed gần nhau cho chuỗi ngẫu nhiên khác hẳn nhau.
        seed = (seed ^ (seed >>> 30)) * 0xbf58476d1ce4e5b9L;
        seed = (seed ^ (seed >>> 27)) * 0x94d049bb133111ebL;
        return new SplittableRandom(seed ^ (seed >>> 31));
    }

    private static double[] normalize(double[] weights) {
        double sum = 0;
        for (double weight : weights) {
            sum += weight;
        }
        double[] result = new double[weights.length];
        for (int i = 0; i < weights.length; i++) {
            result[i] = weights[i] / sum;
        }
        return result;
    }

    private static double[] boostDaytime(double[] weights, double factor) {
        double[] result = weights.clone();
        for (int hour = 9; hour <= 16; hour++) {
            result[hour] *= factor;
        }
        return result;
    }

    private static double round(double value, int digits) {
        double scale = Math.pow(10, digits);
        return Math.round(value * scale) / scale;
    }
}
