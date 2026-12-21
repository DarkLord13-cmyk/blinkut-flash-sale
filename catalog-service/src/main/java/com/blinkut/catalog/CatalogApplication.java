package com.blinkut.catalog;

import com.blinkut.common.BlinkutConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

@SpringBootApplication
@EnableScheduling
@ComponentScan("com.blinkut")
public class CatalogApplication {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(CatalogApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "catalog-service",
                "server.port", BlinkutConfig.env("CATALOG_PORT", "3001")
        ));
        app.run(args);
    }
}
