package fit.se.smartdormitorymanagementsystemiot.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Lọc chuỗi tiêu thụ điện nước toàn KTX.
 * {@code from}/{@code to} dạng {@code YYYY-MM-DD} theo giờ Việt Nam, tính cả hai đầu;
 * {@code unit} là {@code HOUR} hoặc {@code DAY} (mặc định {@code DAY}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UtilityUsageSeriesRequest {
    private String from;
    private String to;
    private String unit;
}
