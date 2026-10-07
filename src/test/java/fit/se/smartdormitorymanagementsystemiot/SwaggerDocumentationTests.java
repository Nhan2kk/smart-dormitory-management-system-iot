package fit.se.smartdormitorymanagementsystemiot;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import fit.se.smartdormitorymanagementsystemiot.config.OpenApiConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoRepositoriesAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
        classes = SwaggerDocumentationTests.DocumentationApplication.class,
        properties = {
            "spring.config.import=",
            "springdoc.api-docs.enabled=true",
            "springdoc.swagger-ui.enabled=true",
            // Bản deploy công khai: Swagger chỉ để xem, không có nút "Try it out".
            "SWAGGER_TRY_IT_OUT_METHODS=none"
        })
@AutoConfigureMockMvc
class SwaggerDocumentationTests {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {
        MongoAutoConfiguration.class, DataMongoAutoConfiguration.class, DataMongoRepositoriesAutoConfiguration.class
    })
    @Import({IotController.class, OpenApiConfig.class})
    static class DocumentationApplication {}

    @Autowired
    private MockMvc mockMvc;

    @Test
    void swaggerLoadsThroughPublicDomainPrefix() throws Exception {
        mockMvc.perform(get("/api/sdms/v1/v3/api-docs")
                        .contextPath("/api/sdms/v1")
                        .header("X-Forwarded-Host", "sdms-server.duckdns.org")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Prefix", "/iot/api/sdms/v1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("Smart Dormitory IoT Service API"))
                .andExpect(jsonPath("$.servers[0].url")
                        .value("https://sdms-server.duckdns.org/iot/api/sdms/v1"))
                .andExpect(jsonPath("$.paths['/iot/test'].post").exists())
                .andExpect(jsonPath("$.components.securitySchemes.deviceKey.name").value("X-Device-Key"));

        mockMvc.perform(get("/api/sdms/v1/v3/api-docs/swagger-config")
                        .contextPath("/api/sdms/v1")
                        .header("X-Forwarded-Host", "sdms-server.duckdns.org")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Prefix", "/iot/api/sdms/v1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("/iot/api/sdms/v1/v3/api-docs"))
                .andExpect(jsonPath("$.supportedSubmitMethods[0]").value("none"));

        mockMvc.perform(get("/api/sdms/v1/swagger-ui/index.html").contextPath("/api/sdms/v1"))
                .andExpect(status().isOk());
    }
}
