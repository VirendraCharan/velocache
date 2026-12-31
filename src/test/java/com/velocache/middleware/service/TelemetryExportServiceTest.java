package com.velocache.middleware.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class TelemetryExportServiceTest {
    @TempDir Path root;

    private static final ForecastFileIdentity IDENTITY = new ForecastFileIdentity("synthetic", "/api/data");
    private static final String FILENAME =
            "ff33f99ad534424fe74aedc5704bcfbe3c104f0e1c2e21eb7772bae9e26fa849-export.csv";

    @Test
    void replacesV3ExportWithChronologicalRowsAndLeavesV2Alone() throws Exception {
        var traffic = mock(TenantTrafficService.class);
        when(traffic.getCountsByEpochMinute("synthetic", "/api/data"))
                .thenReturn(new TreeMap<>(Map.of(
                        29979358L, 1, 29979359L, 10, 29979360L, 1, 29979361L, 10, 29979362L, 1)));
        Path directory = Files.createDirectory(root.resolve("v3"));
        Path legacy = Files.createDirectory(root.resolve("v2")).resolve(FILENAME);
        Files.writeString(legacy, "v2,\"synthetic\",\"/api/data\"\nminute,request_count\n1438,1\n");
        Path target = directory.resolve(FILENAME);
        Files.writeString(target, "previous export");

        new TelemetryExportService(traffic, directory).exportToCsv(IDENTITY);

        assertEquals("""
                v3,"synthetic","/api/data"
                epoch_minute,request_count
                29979358,1
                29979359,10
                29979360,1
                29979361,10
                29979362,1
                """, Files.readString(target));
        assertEquals("v2,\"synthetic\",\"/api/data\"\nminute,request_count\n1438,1\n",
                Files.readString(legacy));
        assertOnlyExportPresent(directory);
    }

    @Test
    void preservesPreviousExportAndCleansTempFileWhenAtomicReplaceFails() throws Exception {
        var traffic = mock(TenantTrafficService.class);
        when(traffic.getCountsByEpochMinute("synthetic", "/api/data"))
                .thenReturn(Map.of(29979358L, 1));
        Path directory = Files.createDirectory(root.resolve("v3"));
        Path target = directory.resolve(FILENAME);
        Files.writeString(target, "previous export");
        var exporter = new TelemetryExportService(traffic, directory);

        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.move(any(Path.class), eq(target),
                    eq(StandardCopyOption.ATOMIC_MOVE), eq(StandardCopyOption.REPLACE_EXISTING)))
                    .thenThrow(new AtomicMoveNotSupportedException("temporary", "target", "test"));
            assertThrows(AtomicMoveNotSupportedException.class, () -> exporter.exportToCsv(IDENTITY));
        }

        assertEquals("previous export", Files.readString(target));
        assertOnlyExportPresent(directory);
    }

    private void assertOnlyExportPresent(Path directory) throws Exception {
        try (var paths = Files.list(directory)) {
            assertEquals(java.util.List.of(directory.resolve(FILENAME)), paths.toList());
        }
    }
}
