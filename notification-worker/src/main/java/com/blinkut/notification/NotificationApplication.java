package com.blinkut.notification;

import com.blinkut.common.BlinkutConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

@SpringBootApplication
@EnableScheduling
@ComponentScan("com.blinkut")
public class NotificationApplication {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(NotificationApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "notification-worker",
                "server.port", BlinkutConfig.env("NOTIFICATION_PORT", "3004")
        ));
        app.run(args);
    }
}
