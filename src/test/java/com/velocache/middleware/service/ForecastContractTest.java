package com.velocache.middleware.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static com.velocache.middleware.ForecastFixtures.*;
import static com.velocache.middleware.service.ForecastContract.Freshness.*;
import static org.junit.jupiter.api.Assertions.*;

class ForecastContractTest {
    @TempDir Path directory;
    private final ForecastContract contract = new ForecastContract(new ObjectMapper());

    @Test
    void acceptsWorkerOutputWithExactIdentityAndInstants() throws Exception {
        var data = contract.read(Files.writeString(directory.resolve(WORKER_FILENAME), YEAR_END_WORKER_OUTPUT).toFile());
        assertEquals(new ForecastFileIdentity("synthetic", "/api/data"), ForecastFileIdentity.from(data));
        assertEquals(WORKER_GENERATION, data.generatedAt());
        assertEquals(Instant.parse("2027-01-01T00:02:00Z"), data.latestObservedAt());
        assertEquals(Instant.parse("2027-01-01T00:03:00Z"), data.predictedSpikeAt());
        assertEquals(4.6, data.currentBaseline());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "4", "3.0", "\"3\"", "true", "null", "4294967299"})
    void rejectsUnsupportedVersionsAndVersionTypes(String version) throws Exception {
        rejects(YEAR_END_WORKER_OUTPUT.replace("\"schema_version\": 3", "\"schema_version\": " + version));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "2027-01-01T00:02:27", "2027-01-01T00:02:27.418+00:00", "2027-01-01T00:02:27Z",
            "2027-01-01T00:02:27.418000Z", "2027-02-30T00:02:27.418Z", "2027-01-01T24:00:00.000Z",
            "2026-12-31T23:59:60.000Z", "2027-01-01T00:02:27.418z"
    })
    void rejectsMalformedAndNoncanonicalTimestamps(String value) throws Exception {
        rejects(YEAR_END_WORKER_OUTPUT.replace("2027-01-01T00:02:27.418Z", value));
    }

    @Test
    void rejectsBadTypesAlignmentOutcomesAndAbsentFields() throws Exception {
        for (String json : new String[]{
                YEAR_END_WORKER_OUTPUT.replace("\"synthetic\"", "42"),
                YEAR_END_WORKER_OUTPUT.replace("\"/api/data\"", "null"),
                YEAR_END_WORKER_OUTPUT.replace("\"high\"", "false"),
                YEAR_END_WORKER_OUTPUT.replace("\"rhythm\"", "\"trend\""),
                YEAR_END_WORKER_OUTPUT.replace("\"rhythm\"", "\"none\""),
                YEAR_END_WORKER_OUTPUT.replace("\"reason\": null", "\"reason\": \"no_spike\""),
                YEAR_END_WORKER_OUTPUT.replace("\"reason\": null", "\"unexpected\": null"),
                YEAR_END_WORKER_OUTPUT.replace("\"schema_version\": 3", "\"unexpected\": 3"),
                YEAR_END_WORKER_OUTPUT.replace("\"latest_observed_at\":", "\"unexpected\":"),
                YEAR_END_WORKER_OUTPUT.replace("\"2027-01-01T00:02:00.000Z\"", "null"),
                YEAR_END_WORKER_OUTPUT.replace("\"2027-01-01T00:03:00.000Z\"", "null"),
                YEAR_END_WORKER_OUTPUT.replace("2027-01-01T00:02:00.000Z", "2027-01-01T00:02:00.001Z"),
                YEAR_END_WORKER_OUTPUT.replace("2027-01-01T00:03:00.000Z", "2027-01-01T00:03:01.000Z"),
                YEAR_END_WORKER_OUTPUT.replace("4.6", "\"4.6\""),
                YEAR_END_WORKER_OUTPUT.replace("4.6", "null"),
                YEAR_END_WORKER_OUTPUT.replace("4.6", "0"),
                YEAR_END_WORKER_OUTPUT.replace("4.6", "1e309"),
                YEAR_END_WORKER_OUTPUT.replace("4.6", "2147483648"),
                YEAR_END_WORKER_OUTPUT.replace("\"schema_version\": 3", "\"schema_version\": 2,\"schema_version\": 3"),
                YEAR_END_WORKER_OUTPUT + "{}",
                "{"
        }) {
            rejects(json);
        }
    }

    @Test
    void rejectsIdentitySwapsAndIncorrectDigest() throws Exception {
        rejects(YEAR_END_WORKER_OUTPUT.replace("\"synthetic\"", "\"Synthetic\""));
        rejects(YEAR_END_WORKER_OUTPUT.replace("\"/api/data\"", "\"/api/Data\""));
        var wrongPath = Files.writeString(directory.resolve("0".repeat(64) + "-forecast.json"), YEAR_END_WORKER_OUTPUT);
        assertThrows(IllegalArgumentException.class, () -> contract.read(wrongPath.toFile()));
    }

    @Test
    void enforcesGenerationAgeIndependentlyOfObservationAge() throws Exception {
        String emptyHistory = YEAR_END_WORKER_OUTPUT
                .replace("\"2027-01-01T00:02:00.000Z\"", "null")
                .replace("\"2027-01-01T00:03:00.000Z\"", "null")
                .replace("\"high\"", "\"low\"").replace("\"rhythm\"", "\"none\"")
                .replace("\"reason\": null", "\"reason\": \"insufficient_history\"").replace("4.6", "null");
        var data = contract.read(Files.writeString(directory.resolve(WORKER_FILENAME), emptyHistory).toFile());
        assertEquals(INVALID, contract.freshness(data, WORKER_GENERATION.minusMillis(1)));
        assertEquals(VALID, contract.freshness(data, WORKER_GENERATION.plusMillis(899_999)));
        assertEquals(VALID, contract.freshness(data, WORKER_GENERATION.plusMillis(900_000)));
        assertEquals(STALE, contract.freshness(data, WORKER_GENERATION.plusMillis(900_001)));
    }

    private void rejects(String json) throws Exception {
        var file = Files.writeString(directory.resolve(WORKER_FILENAME), json).toFile();
        assertThrows(RuntimeException.class, () -> contract.read(file), json);
    }
}
