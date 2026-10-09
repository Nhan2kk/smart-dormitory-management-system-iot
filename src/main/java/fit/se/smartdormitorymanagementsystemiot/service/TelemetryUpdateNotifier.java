package fit.se.smartdormitorymanagementsystemiot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Báo server các phòng vừa có số đo giờ mới để server đẩy WebSocket cho web và mobile.
 * Gom theo lô (mô phỏng tạo số đo cho mọi phòng cùng lúc đầu giờ) rồi gửi một request mỗi chu kỳ.
 * Chỉ là tín hiệu làm mới: gửi lỗi thì giữ lại cho lần sau, client vẫn tải lại khi mở màn hình.
 */
@Slf4j
@Component
public class TelemetryUpdateNotifier {
    /** Giới hạn số phòng mỗi request (khớp giới hạn của server). */
    private static final int BATCH_SIZE = 2000;

    private final Map<String, Instant> pending = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;
    private final String url;
    private final String serviceToken;

    public TelemetryUpdateNotifier(
            @Value("${app.server.base-url:http://localhost:8080/api/sdms/v1}") String serverBaseUrl,
            @Value("${app.server.service-token:}") String serviceToken) {
        this.url = serverBaseUrl.replaceAll("/+$", "") + "/internal/iot/telemetry/updated";
        this.serviceToken = serviceToken;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /** Ghi nhận phòng vừa có số đo; giữ mốc giờ mới nhất nếu một phòng có nhiều giờ (bù giờ thiếu). */
    public void record(String roomCode, Instant recordedAt) {
        if (roomCode == null || roomCode.isBlank() || recordedAt == null) {
            return;
        }
        pending.merge(roomCode.trim().toUpperCase(Locale.ROOT), recordedAt,
                (current, next) -> next.isAfter(current) ? next : current);
    }

    @Scheduled(fixedDelayString = "${app.iot.telemetry-notify.poll-ms:10000}")
    public void flush() {
        if (pending.isEmpty() || serviceToken == null || serviceToken.isBlank()) {
            return;
        }
        List<Map<String, Object>> rooms = new ArrayList<>();
        Map<String, Instant> taken = new LinkedHashMap<>();
        for (String roomCode : List.copyOf(pending.keySet())) {
            if (taken.size() >= BATCH_SIZE) break;
            Instant recordedAt = pending.remove(roomCode);
            if (recordedAt == null) continue;
            taken.put(roomCode, recordedAt);
            rooms.add(Map.of("roomCode", roomCode, "recordedAt", recordedAt.toString()));
        }
        if (rooms.isEmpty()) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Service-Token", serviceToken)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of("rooms", rooms))))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                requeue(taken);
                log.warn("Server từ chối thông báo số đo mới (HTTP {}): {}", response.statusCode(), response.body());
            } else {
                log.info("Đã báo server {} phòng có số đo mới", rooms.size());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            requeue(taken);
        } catch (Exception exception) {
            requeue(taken);
            log.warn("Không báo được server số đo mới: {}", exception.getMessage());
        }
    }

    private void requeue(Map<String, Instant> taken) {
        taken.forEach(this::record);
    }
}
