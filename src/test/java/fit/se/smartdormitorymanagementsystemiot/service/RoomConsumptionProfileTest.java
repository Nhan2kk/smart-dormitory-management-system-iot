package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class RoomConsumptionProfileTest {
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    // 4 tuần học kỳ (không trùng lễ, thi) để so với bảng kỳ vọng.
    private static final LocalDate STUDY_FROM = LocalDate.of(2026, 9, 7);
    private static final int ROOMS = 8;
    private static final int DAYS = 28;

    private static Instant hourEnd(LocalDate date, int startHour) {
        return date.atTime(startHour, 0).atZone(VN).toInstant().plusSeconds(3600);
    }

    /** Trung bình kWh/ngày và L/ngày trên ngày học cho phòng {@code occupants} người. */
    private static double[] dailyMeans(int occupants) {
        double kwh = 0;
        double liters = 0;
        int days = 0;
        for (int room = 0; room < ROOMS; room++) {
            for (int day = 0; day < DAYS; day++) {
                LocalDate date = STUDY_FROM.plusDays(day);
                if (RoomConsumptionProfile.dayType(date) != RoomConsumptionProfile.DayType.STUDY) {
                    continue;
                }
                days++;
                for (int hour = 0; hour < 24; hour++) {
                    var usage = RoomConsumptionProfile.forHour("B" + (200 + room), "B", occupants,
                            hourEnd(date, hour), false);
                    kwh += usage.electricityKwh();
                    liters += usage.waterLiters();
                }
            }
        }
        return new double[] {kwh / days, liters / days};
    }

    @Test
    void dailyUsageFollowsResidentCountWithLowerUsagePerPersonInLargeRooms() {
        // Khoảng kỳ vọng ngày học (mục 4.5 của kế hoạch): {min kWh, max kWh, min L, max L}.
        double[][] expected = {
            {0.02, 0.15, 0, 10},
            {1.3, 2.5, 70, 140},
            {2.5, 4.0, 150, 250},
            {3.4, 5.0, 230, 360},
            {4.3, 6.0, 310, 480},
            {5.0, 7.0, 390, 600},
            {5.6, 7.7, 470, 710},
            {6.2, 8.5, 550, 830},
            {6.9, 9.4, 630, 950},
        };
        double previousPerPerson = Double.MAX_VALUE;
        for (int occupants = 0; occupants < expected.length; occupants++) {
            double[] means = dailyMeans(occupants);
            assertTrue(means[0] >= expected[occupants][0] && means[0] <= expected[occupants][1],
                    occupants + " người: điện " + means[0]);
            assertTrue(means[1] >= expected[occupants][2] && means[1] <= expected[occupants][3],
                    occupants + " người: nước " + means[1]);
            if (occupants >= 2) {
                double perPerson = means[0] / occupants;
                assertTrue(perPerson < previousPerPerson, "mức điện/người phải giảm khi phòng đông hơn");
                previousPerPerson = perPerson;
            }
        }
    }

    @Test
    void resultIsReproducibleAndMeterSafe() {
        for (int occupants = 0; occupants <= 10; occupants++) {
            for (int hour = 0; hour < 24; hour++) {
                Instant end = hourEnd(STUDY_FROM, hour);
                var usage = RoomConsumptionProfile.forHour("C303", "C", occupants, end, false);
                assertEquals(usage, RoomConsumptionProfile.forHour("C303", "C", occupants, end, false));
                assertTrue(usage.electricityKwh() > 0);
                assertTrue(usage.waterLiters() >= 0);
                assertTrue(usage.waterActiveSeconds() <= 3600);
                assertTrue(usage.peakPowerW() >= usage.avgPowerW());
                assertTrue(usage.peakFlowRateLpm() >= usage.avgFlowRateLpm());
                assertTrue(usage.presentResidents() <= occupants);
            }
        }
    }

    @Test
    void normalDataNeverLooksLikeNightLeakOrOverload() {
        for (int occupants = 0; occupants <= 8; occupants++) {
            for (int day = 0; day < 60; day++) {
                LocalDate date = LocalDate.of(2026, 4, 1).plusDays(day);
                for (int hour = 0; hour < 24; hour++) {
                    Instant end = hourEnd(date, hour);
                    var usage = RoomConsumptionProfile.forHour("A3" + occupants, "A", occupants, end, false);
                    int endHour = end.atZone(VN).getHour();
                    boolean nightLeakRule = endHour >= 1 && endHour <= 5
                            && usage.avgFlowRateLpm() >= 0.2 && usage.waterActiveMinutes() >= 15;
                    assertFalse(nightLeakRule, "dữ liệu bình thường không được kích hoạt luật rò rỉ");
                    assertTrue(usage.peakPowerW() < 2000.0, "dữ liệu bình thường không được quá tải");
                    assertTrue(usage.peakFlowRateLpm() < 12.0);
                }
            }
        }
    }

    @Test
    void emptyRoomIsQuietExceptOccasionalCleaning() {
        int wetDays = 0;
        for (int day = 0; day < 28; day++) {
            LocalDate date = STUDY_FROM.plusDays(day);
            double liters = 0;
            for (int hour = 0; hour < 24; hour++) {
                var usage = RoomConsumptionProfile.forHour("A104", "A", 0, hourEnd(date, hour), false);
                assertTrue(usage.electricityKwh() <= 0.006, "phòng trống chỉ có điện chờ");
                if (hour < 8 || hour > 10) {
                    assertEquals(0.0, usage.waterLiters(), "phòng trống chỉ có nước khi dọn phòng");
                }
                liters += usage.waterLiters();
            }
            if (liters > 0) {
                wetDays++;
            }
        }
        assertTrue(wetDays <= 10, "phòng trống chỉ được dọn vài lần mỗi tháng");
    }

    @Test
    void leakScenarioLabelsTheSameHoursThatCarryTheLeakWater() {
        LocalDate date = LocalDate.of(2026, 10, 7);
        for (int hour = 0; hour < 24; hour++) {
            var normal = RoomConsumptionProfile.forHour("A205", "A", 0, hourEnd(date, hour), false);
            var leaking = RoomConsumptionProfile.forHour("A205", "A", 0, hourEnd(date, hour), true);
            boolean leakHour = hour >= 1 && hour <= 4;
            assertEquals(leakHour, leaking.leakActive());
            if (leakHour) {
                assertTrue(leaking.waterLiters() > normal.waterLiters());
                assertTrue(leaking.waterActiveMinutes() >= 45);
                assertTrue(leaking.avgFlowRateLpm() >= 0.2);
            } else {
                assertEquals(normal, leaking);
            }
        }
    }
}
