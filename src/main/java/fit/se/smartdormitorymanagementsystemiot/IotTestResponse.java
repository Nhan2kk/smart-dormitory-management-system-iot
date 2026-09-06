package fit.se.smartdormitorymanagementsystemiot;

import java.time.OffsetDateTime;

public record IotTestResponse(
        String status,
        String message,
        String deviceId,
        String receivedMessage,
        OffsetDateTime receivedAt) {
}
