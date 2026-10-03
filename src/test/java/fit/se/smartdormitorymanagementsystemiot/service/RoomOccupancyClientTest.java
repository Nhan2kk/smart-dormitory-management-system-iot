package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fit.se.smartdormitorymanagementsystemiot.config.JacksonConfig;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RoomOccupancyClientTest {
    @Test
    void parsesServerSnapshotWithTheServiceObjectMapper() throws Exception {
        // Đúng định dạng server trả về (OffsetDateTime UTC, nano giây) và đúng ObjectMapper IoT đang dùng.
        String body = """
                {"asOf":"2026-10-03T16:21:14.113254149Z","rooms":[
                  {"roomCode":"A101","capacity":4,"status":"ACTIVE","occupantsCount":3,"hasAssignedDevice":true},
                  {"roomCode":"B205","capacity":8,"status":"EMPTY","occupantsCount":0,"hasAssignedDevice":false}]}
                """;

        var snapshot = RoomOccupancyClient.parse(new JacksonConfig().objectMapper(), body);

        assertEquals(Instant.parse("2026-10-03T16:21:14.113254149Z"), snapshot.asOf());
        assertEquals(2, snapshot.rooms().size());
        assertEquals(new RoomOccupancyClient.RoomEntry("B205", 8, "EMPTY", 0, false), snapshot.rooms().get(1));
        assertTrue(snapshot.rooms().get(0).hasAssignedDevice());
    }
}
