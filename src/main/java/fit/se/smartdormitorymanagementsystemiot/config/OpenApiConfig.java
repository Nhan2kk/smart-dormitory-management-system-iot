package fit.se.smartdormitorymanagementsystemiot.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {
    @Bean
    OpenAPI iotOpenApi() {
        return new OpenAPI()
                .info(new Info().title("Smart Dormitory IoT Service API").version("v1"))
                .components(new Components().addSecuritySchemes(
                        "deviceKey",
                        new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-Device-Key")));
    }
}
