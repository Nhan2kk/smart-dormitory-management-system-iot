package fit.se.smartdormitorymanagementsystemiot.models;

import java.time.ZonedDateTime;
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

    /** Ngữ cảnh thời gian (giờ, thứ, cuối tuần) của một mốc giờ Việt Nam. */
    public static TimeContext of(ZonedDateTime time) {
        int dayOfWeek = time.getDayOfWeek().getValue();
        return new TimeContext(time.getHour(), dayOfWeek, dayOfWeek >= 6);
    }
}
