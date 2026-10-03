package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class RoomConsumptionProfileTest {
    @Test
    void dailyUsageGrowsWithActualResidentCountAndEmptyRoomIsQuiet() {
        Instant firstEnd = Instant.parse("2026-10-01T18:00:00Z");
        double previousElectricity = -1;
        double previousWater = -1;
        for (int occupants = 0; occupants <= 9; occupants++) {
            double electricity = 0;
            double water = 0;
            for (int hour = 0; hour < 24; hour++) {
                var current = RoomConsumptionProfile.forHour("B202", occupants,
                        firstEnd.plusSeconds(hour * 3600L), false);
                electricity += current.electricityKwh();
                water += current.waterM3();
                assertEquals(current, RoomConsumptionProfile.forHour("B202", occupants,
                        firstEnd.plusSeconds(hour * 3600L), false));
            }
            assertTrue(electricity > previousElectricity);
            if (occupants > 0) {
                assertTrue(water > previousWater);
            } else {
                assertTrue(electricity < .2);
                assertTrue(water <= .003);
            }
            previousElectricity = electricity;
            previousWater = water;
        }
    }

    @Test
    void emptyRoomCanStillHaveALeakScenario() {
        var normal = RoomConsumptionProfile.forHour("B202", 0,
                Instant.parse("2026-10-01T20:00:00Z"), false);
        var leaking = RoomConsumptionProfile.forHour("B202", 0,
                Instant.parse("2026-10-01T20:00:00Z"), true);
        assertTrue(leaking.waterM3() > normal.waterM3());
    }
}
