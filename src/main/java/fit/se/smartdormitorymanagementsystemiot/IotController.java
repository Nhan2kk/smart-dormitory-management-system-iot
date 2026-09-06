package fit.se.smartdormitorymanagementsystemiot;

import jakarta.validation.Valid;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class IotController {

    @PostMapping("/iot/test")
    public ResponseEntity<IotTestResponse> test(@Valid @RequestBody IotTestRequest request) {
        return ResponseEntity.ok(new IotTestResponse(
                "online",
                "IoT Service đã nhận dữ liệu kiểm tra thành công.",
                request.deviceId(),
                request.message(),
                OffsetDateTime.now(ZoneOffset.UTC)));
    }

    @PostMapping("/health/live")
    public ResponseEntity<Map<String, String>> liveness() {
        return ResponseEntity.ok(Map.of(
                "status", "alive",
                "message", "IoT Service đang hoạt động."));
    }
}
