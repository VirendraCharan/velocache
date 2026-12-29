package com.velocache.middleware.scheduler;

import com.velocache.middleware.service.TelemetryExportService;
import com.velocache.middleware.service.TenantTrafficService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.velocache.middleware.service.TelemetryKey;
import java.util.Set;

@Component
public class TelemetryExportScheduler {
    @Autowired
    private TenantTrafficService trafficService;
    @Autowired
    private TelemetryExportService exportService;
    private static final Logger logger = LoggerFactory.getLogger(TelemetryExportScheduler.class);

    @Scheduled(fixedDelay = 30000)
    public void checkIn() {
        Set<String> keys = trafficService.getAllTrafficKeys();

        int exported = 0;
        for (String key : keys) {
            try {
                exportService.exportToCsv(TelemetryKey.parse(key));
                exported++;
            } catch (Exception e) {
                logger.warn("Skipping telemetry export ({})", e.getClass().getSimpleName());
            }
        }
        logger.info("Exported telemetry for {} tenant/endpoint pairs", exported);
    }
}
