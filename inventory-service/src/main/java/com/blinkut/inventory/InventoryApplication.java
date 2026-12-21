package com.blinkut.inventory;

import com.blinkut.common.*;
import org.h2.tools.Server;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Files;
import java.nio.file.Path;

@SpringBootApplication
@EnableScheduling
@ComponentScan("com.blinkut")
public class InventoryApplication {
    private static Server h2TcpServer;

    public static void main(String[] args) throws Exception {
        String storageMode = BlinkutConfig.env("STORAGE_MODE", "h2");
        if (!"postgres".equalsIgnoreCase(storageMode)) {
            int port = BlinkutConfig.envInt("H2_TCP_PORT", 9092);
            Path dataDir = Path.of(BlinkutConfig.env("DATA_DIR", "data")).toAbsolutePath();
            Files.createDirectories(dataDir);
            h2TcpServer = Server.createTcpServer("-tcp", "-tcpAllowOthers", "-tcpPort", String.valueOf(port), "-ifNotExists").start();
            System.out.println("H2 TCP server started on port " + port + " (PostgreSQL mode)");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (h2TcpServer != null) h2TcpServer.stop();
            }));
        }
        SpringApplication app = new SpringApplication(InventoryApplication.class);
        app.setDefaultProperties(java.util.Map.of(
                "spring.application.name", "inventory-service",
                "server.port", BlinkutConfig.env("INVENTORY_PORT", "3002")
        ));
        app.run(args);
    }
}
