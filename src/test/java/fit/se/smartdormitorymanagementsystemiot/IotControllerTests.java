package fit.se.smartdormitorymanagementsystemiot;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class IotControllerTests {
    @Autowired
    private MockMvc mockMvc;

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
}
