package com.velocache.middleware.service;

import com.velocache.middleware.dto.ForecastData;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.regex.Pattern;

@Component
public class ForecastContract {
    private static final Pattern UTC_TIMESTAMP =
            Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z");
    private static final DateTimeFormatter MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final Duration MAX_AGE = Duration.ofMinutes(15);
    private final ObjectReader reader;

    public enum Freshness { VALID, STALE, INVALID }

    public ForecastContract(ObjectMapper mapper) {
        reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public ForecastData read(File file) throws IOException {
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS), "Invalid forecast file");
        JsonNode document;
        try (var stream = Files.newInputStream(file.toPath())) {
            document = reader.readTree(stream);
        }
        require(document != null && document.isObject(), "Expected forecast object");
        JsonNode version = document.path("schema_version");
        require(version.isIntegralNumber() && version.canConvertToInt() && version.intValue() == 3,
                "Unsupported forecast schema");

        var identity = new ForecastFileIdentity(text(document, "tenant_id", false),
                text(document, "endpoint", false));
        require(identity.forecastName().equals(file.getName())
                        && identity.forecastName().equals(file.getCanonicalFile().getName()),
                "Forecast filename does not match identity");
        Instant generated = timestamp(document, "generated_at", false);
        Instant observed = timestamp(document, "latest_observed_at", true);
        Instant spike = timestamp(document, "predicted_spike_at", true);
        String confidence = text(document, "confidence", false);
        String method = text(document, "method", false);
        String reason = text(document, "reason", true);
        Double baseline = baseline(document);

        boolean validOutcome = switch (method) {
            case "rhythm", "trend" -> confidence.equals(method.equals("rhythm") ? "high" : "low")
                    && observed != null && spike != null && baseline != null && reason == null;
            case "none" -> spike == null && reason != null && switch (reason) {
                case "insufficient_history" -> confidence.equals("low") && baseline == null;
                case "no_spike" -> confidence.equals("none") && observed != null && baseline != null;
                case "stale_observations", "future_observations" ->
                        confidence.equals("none") && observed != null && baseline == null;
                default -> false;
            };
            default -> false;
        };
        require(validOutcome, "Inconsistent forecast outcome");
        return new ForecastData(identity.tenant(), identity.endpoint(), generated, observed, spike,
                confidence, method, baseline);
    }

    public Freshness freshness(ForecastData forecast, Instant now) {
        Instant generated = forecast.generatedAt();
        Instant observed = forecast.latestObservedAt();
        if (generated.isAfter(now) || (observed != null && observed.isAfter(generated))) {
            return Freshness.INVALID;
        }
        Instant cutoff = now.minus(MAX_AGE);
        return generated.isBefore(cutoff) || (observed != null && observed.isBefore(cutoff))
                ? Freshness.STALE : Freshness.VALID;
    }

    private static Instant timestamp(JsonNode document, String name, boolean minuteAligned) {
        String value = text(document, name, minuteAligned);
        if (value == null) {
            return null;
        }
        require(UTC_TIMESTAMP.matcher(value).matches() && !value.startsWith("0000-"),
                "Noncanonical " + name);
        Instant instant = Instant.parse(value);
        require(MILLIS.format(instant).equals(value), "Noncanonical " + name);
        if (minuteAligned) {
            require(!instant.isBefore(Instant.EPOCH) && instant.getEpochSecond() % 60 == 0
                    && instant.getNano() == 0, "Invalid minute bucket " + name);
        }
        return instant;
    }

    private static String text(JsonNode document, String name, boolean nullable) {
        JsonNode node = document.path(name);
        if (nullable && node.isNull()) {
            return null;
        }
        require(node.isString(), "Invalid " + name);
        return node.stringValue();
    }

    private static Double baseline(JsonNode document) {
        JsonNode node = document.path("current_baseline");
        if (node.isNull()) {
            return null;
        }
        require(node.isNumber(), "Invalid baseline type");
        double value = node.doubleValue();
        require(Double.isFinite(value) && value >= 1 && value <= Integer.MAX_VALUE, "Invalid baseline value");
        return value;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
