package com.velocache.middleware.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@Service
public class TelemetryExportService {
    private final TenantTrafficService trafficService;
    private final Path directory;

    public TelemetryExportService(TenantTrafficService trafficService,
            @Value("${velocache.forecast-directory:forecaster/v3}") Path directory) {
        this.trafficService = trafficService;
        this.directory = directory;
    }

    private static String quote(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    public void exportToCsv(ForecastFileIdentity identity) throws IOException {
        var counts = trafficService.getCountsByEpochMinute(identity.tenant(), identity.endpoint());
        Files.createDirectories(directory);
        Path target = directory.resolve(identity.digest() + "-export.csv");
        Path temp = Files.createTempFile(directory, "export-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) {
                writer.write("v3," + quote(identity.tenant()) + "," + quote(identity.endpoint()) + "\n");
                writer.write("epoch_minute,request_count\n");
                for (var entry : counts.entrySet()) {
                    writer.write(entry.getKey() + "," + entry.getValue() + "\n");
                }
            }
            // Fail closed if atomic replacement is unavailable. Keep the previous export.
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
