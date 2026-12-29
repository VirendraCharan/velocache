import java.nio.file.Path;
import java.util.Arrays;
import java.util.TimeZone;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;

public final class FlywayV1Runner {
    private FlywayV1Runner() {}

    public static void main(String[] args) {
        // Keep the disposable JDBC client session on a PostgreSQL-recognized zone.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        String expectedVersion = args.length > 0 ? args[0] : "1";
        int expectedMigrationsExecuted = args.length > 1 ? Integer.parseInt(args[1]) : 1;
        String url = requiredEnvironment("BENCH_JDBC_URL");
        String user = requiredEnvironment("BENCH_DB_USER");
        String password = requiredEnvironment("BENCH_DB_PASSWORD");
        String migrationDirectory = Path.of(requiredEnvironment("BENCH_MIGRATION_DIRECTORY"))
                .toAbsolutePath().toString().replace('\\', '/');

        Flyway flyway = Flyway.configure()
                .dataSource(url, user, password)
                .locations("filesystem:" + migrationDirectory)
                .target(expectedVersion)
                .load();

        MigrateResult result = flyway.migrate();
        flyway.validate();
        var migrationInfo = flyway.info();
        MigrationInfo[] applied = migrationInfo.applied();
        MigrationInfo[] available = migrationInfo.all();
        long successfulV1Count = Arrays.stream(applied)
                .filter(info -> info.getVersion() != null
                        && "1".equals(info.getVersion().getVersion())
                        && info.getState() == MigrationState.SUCCESS)
                .count();
        long failedCount = Arrays.stream(available)
                .filter(info -> info.getState() == MigrationState.FAILED)
                .count();
        long unresolvedAtOrBelowTargetCount = Arrays.stream(available)
                .filter(info -> info.getVersion() != null
                        && info.getVersion().compareTo(MigrationVersion.fromVersion(expectedVersion)) <= 0
                        && info.getState() != MigrationState.SUCCESS)
                .count();
        long successfulExpectedVersionCount = Arrays.stream(applied)
                .filter(info -> info.getVersion() != null
                        && expectedVersion.equals(info.getVersion().getVersion())
                        && info.getState() == MigrationState.SUCCESS)
                .count();

        if (result.migrationsExecuted != expectedMigrationsExecuted || successfulV1Count != 1
                || successfulExpectedVersionCount != 1 || failedCount != 0
                || unresolvedAtOrBelowTargetCount != 0) {
            throw new IllegalStateException("Flyway migration count or successful V1/target history check failed");
        }

        MigrationInfo v1 = Arrays.stream(applied)
                .filter(info -> info.getVersion() != null && "1".equals(info.getVersion().getVersion()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("V1 is absent from Flyway history"));
        MigrationInfo target = Arrays.stream(applied)
                .filter(info -> info.getVersion() != null
                        && expectedVersion.equals(info.getVersion().getVersion()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Expected migration version is absent from Flyway history"));

        System.out.printf("database=%s targetVersion=%s targetChecksum=%s targetState=%s v1Checksum=%s migrationsExecuted=%d%n",
                url.substring(url.lastIndexOf('/') + 1), target.getVersion(), target.getChecksum(),
                target.getState(), v1.getChecksum(), result.migrationsExecuted);
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required environment variable: " + name);
        }
        return value;
    }
}
