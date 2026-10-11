package fit.se.smartdormitorymanagementsystemiot.controller;

import fit.se.smartdormitorymanagementsystemiot.dto.UtilityUsageSeriesDto;
import fit.se.smartdormitorymanagementsystemiot.dto.UtilityUsageSeriesRequest;
import fit.se.smartdormitorymanagementsystemiot.service.UtilityUsageSeriesService;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Chuỗi tiêu thụ điện nước toàn KTX theo giờ/ngày, phục vụ biểu đồ xu hướng của dashboard. */
@RestController
@RequestMapping("/iot/telemetry")
public class UtilityUsageSeriesController {

    private final UtilityUsageSeriesService usageSeriesService;

    public UtilityUsageSeriesController(UtilityUsageSeriesService usageSeriesService) {
        this.usageSeriesService = usageSeriesService;
    }

    @PostMapping("/usage-series")
    public ResponseEntity<?> getUsageSeries(@RequestBody(required = false) UtilityUsageSeriesRequest request) {
        UtilityUsageSeriesRequest filter = request != null ? request : new UtilityUsageSeriesRequest();
        try {
            UtilityUsageSeriesDto series =
                    usageSeriesService.getSeries(filter.getFrom(), filter.getTo(), filter.getUnit());
            return ResponseEntity.ok(series);
        } catch (IllegalArgumentException exception) {
            return ResponseEntity.badRequest().body(Map.of("message", exception.getMessage()));
        }
    }
}
