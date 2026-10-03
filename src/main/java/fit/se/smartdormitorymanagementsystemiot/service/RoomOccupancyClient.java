package fit.se.smartdormitorymanagementsystemiot.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class RoomOccupancyClient {
    public record RoomEntry(String roomCode, int capacity, String status, int occupantsCount,
                            boolean hasAssignedDevice) {}
    public record Snapshot(Instant asOf, List<RoomEntry> rooms) {}

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper objectMapper;
    private final String url;
    private final String serviceToken;

    public RoomOccupancyClient(ObjectMapper objectMapper,
            @Value("${app.server.base-url:http://localhost:8080/api/sdms/v1}") String serverBaseUrl,
            @Value("${app.server.service-token:}") String serviceToken) {
        this.objectMapper = objectMapper;
        this.url = serverBaseUrl.replaceAll("/+$", "") + "/internal/iot/rooms/snapshot";
        this.serviceToken = serviceToken;
    }

    /**
     * Đọc snapshot từ server. {@code asOf} được tự parse vì ObjectMapper Jackson 2 của service không có
     * module java.time (Spring Boot 4 dùng Jackson 3), để Jackson tự đổi sang {@link Instant} sẽ lỗi.
     */
    static Snapshot parse(ObjectMapper objectMapper, String body) throws IOException {
        JsonNode root = objectMapper.readTree(body);
        JsonNode asOf = root.path("asOf");
        JsonNode rooms = root.path("rooms");
        if (!asOf.isTextual() || !rooms.isArray()) {
            throw new IllegalStateException("Room occupancy snapshot is missing asOf or rooms");
        }
        List<RoomEntry> entries = objectMapper.convertValue(rooms, new TypeReference<List<RoomEntry>>() {});
        return new Snapshot(OffsetDateTime.parse(asOf.asText()).toInstant(), entries);
    }

    public Snapshot fetch() {
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new IllegalStateException("SERVER_SERVICE_TOKEN is required for room occupancy snapshot");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("X-Service-Token", serviceToken)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Room occupancy snapshot returned HTTP " + response.statusCode());
            }
            Snapshot snapshot = parse(objectMapper, response.body());
            if (snapshot.asOf().isBefore(Instant.now().minus(Duration.ofMinutes(10)))) {
                throw new IllegalStateException("Room occupancy snapshot is missing or stale");
            }
            return snapshot;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Room occupancy snapshot request interrupted", exception);
        } catch (IOException exception) {
            throw new IllegalStateException("Room occupancy snapshot unavailable", exception);
        }
    }
}
