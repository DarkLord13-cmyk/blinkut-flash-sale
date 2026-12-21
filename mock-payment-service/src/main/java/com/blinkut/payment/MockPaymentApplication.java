package com.blinkut.payment;

import com.blinkut.common.BlinkutConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

@SpringBootApplication(exclude = {DataSourceAutoConfiguration.class})
@EnableScheduling
@ComponentScan(basePackages = "com.blinkut", excludeFilters = {
        @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                com.blinkut.common.DataSourceConfig.class,
                com.blinkut.common.SchemaInitializer.class,
                com.blinkut.common.EventBroker.class,
                com.blinkut.common.OutboxRepository.class
        })
})
public class MockPaymentApplication {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(MockPaymentApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "mock-payment-service",
                "server.port", BlinkutConfig.env("MOCK_PAYMENT_PORT", "3005")
        ));
        app.run(args);
    }
}
