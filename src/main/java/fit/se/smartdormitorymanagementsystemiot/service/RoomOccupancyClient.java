package fit.se.smartdormitorymanagementsystemiot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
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
            Snapshot snapshot = objectMapper.readValue(response.body(), Snapshot.class);
            if (snapshot.asOf() == null || snapshot.rooms() == null
                    || snapshot.asOf().isBefore(Instant.now().minus(Duration.ofMinutes(10)))) {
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
