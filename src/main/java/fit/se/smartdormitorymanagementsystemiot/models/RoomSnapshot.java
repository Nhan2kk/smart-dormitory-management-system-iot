package fit.se.smartdormitorymanagementsystemiot.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RoomSnapshot {
    private String roomId;
    private String roomCode;
    private String buildingCode;
    private int floor;
    private int occupantsCount;
}
