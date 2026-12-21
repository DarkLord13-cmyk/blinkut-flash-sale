package com.blinkut.aiops;

import com.blinkut.common.BlinkutConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Arrays;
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
public class AiOpsApplication {
    public static void main(String[] args) throws Exception {
        if (Arrays.asList(args).contains("--mcp")) {
            new McpStdioRunner(new IncidentAnalyzer(new BlinkutConfig())).run();
            return;
        }
        SpringApplication app = new SpringApplication(AiOpsApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "ai-ops-service",
                "server.port", BlinkutConfig.env("AI_OPS_PORT", "3006")
        ));
        app.run(args);
    }
}
