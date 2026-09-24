package fit.se.smartdormitorymanagementsystemiot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class SmartDormitoryManagementSystemIotApplication {

    public static void main(String[] args) {
        SpringApplication.run(SmartDormitoryManagementSystemIotApplication.class, args);
    }

}
