package fit.se.smartdormitorymanagementsystemiot.models;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "water_hourly_readings")
@CompoundIndexes({
    @CompoundIndex(name = "water_room_time_idx", def = "{'room.roomId': 1, 'recordedAt': -1}"),
    @CompoundIndex(name = "water_room_code_time_idx", def = "{'room.roomCode': 1, 'recordedAt': -1}"),
    @CompoundIndex(name = "water_building_time_idx", def = "{'room.buildingCode': 1, 'recordedAt': -1}")
})
public class WaterHourlyReading {
    @Id
    private String id;

    @Indexed
    private String deviceId;

    @Indexed
    private Instant recordedAt;

    private RoomSnapshot room;
    private WaterMetrics metrics;
    private TimeContext context;
    private AnomalyMeta aiLabel;
    
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WaterMetrics {
        private double startM3;
        private double endM3;
        private double consumptionM3;
        private double consumptionLiters;
        private int activeMinutes;
        private double avgFlowRateLpm;
        private double peakFlowRateLpm;
    }
}
