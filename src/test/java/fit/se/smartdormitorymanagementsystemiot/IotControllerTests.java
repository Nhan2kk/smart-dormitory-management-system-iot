package fit.se.smartdormitorymanagementsystemiot;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class IotControllerTests {
    @Autowired
    private MockMvc mockMvc;

    @Value("${app.iot.device-key}")
    private String configuredDeviceKey;

    @Test
    void testControllerReturnsVietnameseResponse() throws Exception {
        mockMvc.perform(post("/iot/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "esp32-test-01",
                                  "message": "Kiểm tra kết nối"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("online"))
                .andExpect(jsonPath("$.deviceId").value("esp32-test-01"))
                .andExpect(jsonPath("$.message")
                        .value("IoT Service đã nhận dữ liệu kiểm tra thành công."));
    }

    @Test
    void healthEndpointUsesPost() throws Exception {
        mockMvc.perform(post("/health/live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("alive"));

        mockMvc.perform(get("/health/live"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.message")
                        .value("Phương thức HTTP không được hỗ trợ."));
    }

    @Test
    void invalidRequestReturnsVietnameseMessage() throws Exception {
        mockMvc.perform(post("/iot/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "",
                                  "message": ""
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("request_validation_error"));
    }

    @Test
    void testHourlyTelemetryIngestionAndRetrieval() throws Exception {
        // 1. Kiểm tra từ chối khi không có X-Device-Key
        mockMvc.perform(post("/iot/telemetry/hourly")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "ESP32-A205",
                                  "roomCode": "A205"
                                }
                                """))
                .andExpect(status().isUnauthorized());

        // 2. Gửi thành công khi có header X-Device-Key hợp lệ
        mockMvc.perform(post("/iot/telemetry/hourly")
                        .header("X-Device-Key", configuredDeviceKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "ESP32-A205",
                                  "roomCode": "A205",
                                  "buildingCode": "A",
                                  "floor": 2,
                                  "occupantsCount": 4,
                                  "electricity": {
                                    "startKwh": 100.0,
                                    "endKwh": 101.5,
                                    "peakPowerW": 850.0,
                                    "avgPowerW": 250.0,
                                    "minVoltageV": 220.0,
                                    "avgVoltageV": 222.0,
                                    "maxCurrentA": 3.8
                                  },
                                  "water": {
                                    "startM3": 10.0,
                                    "endM3": 10.045,
                                    "activeMinutes": 15,
                                    "avgFlowRateLpm": 3.0,
                                    "peakFlowRateLpm": 8.0
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.electricityReadingId").isNotEmpty())
                .andExpect(jsonPath("$.waterReadingId").isNotEmpty());

        mockMvc.perform(post("/iot/telemetry/rooms/A205/recent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomCode").value("A205"))
                .andExpect(jsonPath("$.electricity").isArray())
                .andExpect(jsonPath("$.water").isArray());
    }
}

