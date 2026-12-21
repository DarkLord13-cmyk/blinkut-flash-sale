package com.blinkut.checkout;

import com.blinkut.common.BlinkutConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

@SpringBootApplication
@EnableScheduling
@ComponentScan("com.blinkut")
public class CheckoutApplication {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(CheckoutApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "checkout-service",
                "server.port", BlinkutConfig.env("CHECKOUT_PORT", "3003")
        ));
        app.run(args);
    }
}
