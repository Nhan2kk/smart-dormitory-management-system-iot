package fit.se.smartdormitorymanagementsystemiot.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Random;

/** Provisional dormitory simulation profile, calibrated per registered resident. */
public final class RoomConsumptionProfile {
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final double[] ELECTRICITY_WEIGHTS = {
        .025, .025, .025, .025, .025, .035,
        .055, .065, .055, .025, .020, .020,
        .020, .020, .020, .025, .035, .055,
        .075, .085, .085, .075, .055, .035
    };
    private static final double[] WATER_WEIGHTS = {
        0, 0, 0, 0, 0, .01,
        .11, .13, .09, .025, .02, .02,
        .025, .02, .02, .02, .035, .07,
        .10, .09, .075, .06, .045, .025
    };

    private RoomConsumptionProfile() {}

    public record Consumption(double electricityKwh, double waterM3) {}

    public static Consumption forHour(String roomCode, int occupants, Instant intervalEnd,
            boolean leakScenario) {
        if (occupants < 0) {
            throw new IllegalArgumentException("occupants must be nonnegative");
        }
        ZonedDateTime local = intervalEnd.minusSeconds(1).atZone(VN_ZONE);
        int hour = local.getHour();
        long seed = 31L * roomCode.hashCode() + 17L * local.toLocalDate().toEpochDay();
        Random random = new Random(seed);
        double residentElectricityDaily = .70 + random.nextDouble() * .50;
        double residentWaterDailyLiters = 65 + random.nextDouble() * 40;
        double sharedElectricityDaily = occupants == 0 ? .05 : .20 + random.nextDouble() * .20;
        double electricity = (sharedElectricityDaily + occupants * residentElectricityDaily)
                * ELECTRICITY_WEIGHTS[hour];
        double waterLiters = occupants * residentWaterDailyLiters * WATER_WEIGHTS[hour];

        // Cleaning occurs occasionally even when a room has no registered residents.
        if (occupants == 0 && local.getDayOfWeek().getValue() == 1 && hour == 10) {
            waterLiters = 2.0;
        }
        if (leakScenario && hour >= 2 && hour <= 4) {
            waterLiters += 38.0;
        }
        return new Consumption(Math.round(electricity * 1000.0) / 1000.0,
                Math.round(waterLiters * 10.0) / 10000.0);
    }
}
