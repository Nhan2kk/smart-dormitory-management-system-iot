package fit.se.smartdormitorymanagementsystemiot.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UtilityFilterRequest {
    private String buildingCode;
    private String building;
    private Integer month;
    private Integer year;
    private String status;
    private String keyword;
    private Integer page;
    private Integer size;
    private String roomCode;

    public String resolveBuilding() {
        if (buildingCode != null && !buildingCode.isBlank()) return buildingCode;
        if (building != null && !building.isBlank()) return building;
        return null;
    }
}
