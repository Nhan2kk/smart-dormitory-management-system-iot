package fit.se.smartdormitorymanagementsystemiot.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TimeContext {
    private int hourOfDay;
    private int dayOfWeek;
    private boolean isWeekend;
}
