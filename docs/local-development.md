# Local development

## Prepare a fresh checkout

Use Git, a Docker engine running Linux containers, the Docker Compose plugin and BuildKit. The first build needs access to the base image registries and the Java, Python and JavaScript package registries. Start from the repository root. Free ports 8080 and 5173, and give Docker write access to the checkout's `forecaster/` directory. The app and worker share this bind mount. Both must be able to create or replace ordinary files in `forecaster/v3/`.

Copy [`.env.example`](../.env.example) to `.env` on a fresh checkout using `cp .env.example .env` in a POSIX shell or `Copy-Item .env.example .env` in PowerShell. Keep an existing `.env` when reusing local volumes or signing settings. Fill in distinct, randomly generated credentials for this local project. A password manager works, and `openssl rand -hex 32` is one option if OpenSSL is installed. Generate a separate value for each field and keep them in the ignored `.env`.

| Variable | Required use |
| --- | --- |
| `POSTGRES_PASSWORD` | Password for the active PostgreSQL user `velocache` in `velocache_db`. Keep the established password when reusing the existing volume. |
| `MYSQL_PASSWORD` | Required by Compose interpolation even with targeted startup. MySQL is a retained legacy service. Preserve its established password if you still run it. |
| `VELOCACHE_OPS_KEY` | Key for the dashboard's staff view and the staff API. |
| `VELOCACHE_JWT_SECRET` | Persistent signing secret of at least 32 UTF-8 bytes. Keep the same signing bytes, issuer and audience across restarts for previously issued valid tokens to continue working. |
| `VELOCACHE_DEV_TOKEN_SECRET` | Separate local credential required only for the dev overlay. Use a fresh random value and remove it when no longer needed. |

The default JWT issuer is `velocache` and audience is `velocache-api`. The standard configuration requires persistent signing and leaves local token issuance disabled. The dev overlay activates Spring's `dev` profile and passes the separate issuance secret. Both configurations use the same JWT signing settings. The simulator client reads the dev issuance credential through `VELOCACHE_DEV_SECRET`. [Base Compose file](../docker-compose.yml) · [Dev overlay](../docker-compose.dev.yml) · [Packaged properties](../src/main/resources/application.properties.example)

## Start the standard stack

On an isolated development host, run only the active services. An unqualified `docker compose up` also starts MySQL. The application waits for native PostgreSQL and Redis health checks. PostgreSQL and MySQL use separate volumes. Old MySQL history was never imported into PostgreSQL.

```sh
docker compose config --quiet
docker compose up -d --build postgres redis app forecaster dashboard
docker compose ps
```

Base Compose publishes the API on HTTP port 8080 and the dashboard on HTTP port 5173 on unrestricted host bindings. The database ports are internal. Use a loopback override before enabling the dev issuer.

### Restrict access to the local machine

For Compose 2.24.4 or later, save this override outside the checkout as `velocache-loopback.yml`. Use an absolute path or an appropriate relative path to it in the commands. The `!override` tag replaces the original port mappings. [Compose merge reference](https://docs.docker.com/reference/compose-file/merge/#replace-value)

```yaml
services:
  app:
    ports: !override
      - "127.0.0.1:8080:8080"
  dashboard:
    ports: !override
      - "127.0.0.1:5173:80"
```

Use the same project name and file list for startup and shutdown. For example, from the checkout with the override one directory above it:

```sh
docker compose -p velocache -f docker-compose.yml -f ../velocache-loopback.yml config --quiet
docker compose -p velocache -f docker-compose.yml -f ../velocache-loopback.yml up -d --build postgres redis app forecaster dashboard
docker compose -p velocache -f docker-compose.yml -f ../velocache-loopback.yml ps
```

The base project name is also `velocache`. Choose a distinct name with `-p` for a fresh instance if that name is already in use, and use it consistently. Check that `ps` shows the intended loopback bindings. Keep the dev issuer on a private, isolated development host with inbound access restricted.

## Check application, dependencies and forecast output

| Check | Expected result |
| --- | --- |
| [`/api/health`](http://localhost:8080/api/health) | `200` when the application responds. The liveness route also answered during both database outages in acceptance. |
| [`/actuator/health`](http://localhost:8080/actuator/health) | `200` and `UP` with healthy dependencies, with component details hidden by the packaged configuration. |
| [Dashboard](http://localhost:5173) | The UI loads at this origin. The standard Compose setup enables the automated `demo-rhythm` tenant and the demo views require no ops key. Staff login requires `VELOCACHE_OPS_KEY`. |
| Forecast files | With demo or authenticated traffic, check for recently updated `*-export.csv` and corresponding `*-forecast.json` files under `forecaster/v3/`. Look for `schema_version: 3`, the expected tenant and URI, and a recent UTC `generated_at`. A short history can produce `insufficient_history`. A warm needs a fresh rhythm forecast inside its lead window. |

If files are missing or old, check mount permissions and `docker compose logs --tail 25 app forecaster`, using the same project and files as startup. Compose uses `./forecaster` at `/app/forecaster` for both services. Preserve their shared v3 path if overriding Java's `VELOCACHE_FORECAST_DIRECTORY`. The Phase 5 record covers successful static delivery and API checks. [P3 separately verified browser-to-API integration for the local public dashboard](operational-acceptance.md#p3-browser-verification).

## Issue a local token and smoke-test the API

After setting `VELOCACHE_DEV_TOKEN_SECRET` in the local `.env`, explicitly add the dev and loopback overlays. The issuer can issue a `USER` token for any valid tenant to a caller with the dev secret. Keep it off publicly reachable instances. Use a disposable local tenant.

```sh
docker compose -p velocache -f docker-compose.yml -f docker-compose.dev.yml -f ../velocache-loopback.yml config --quiet
docker compose -p velocache -f docker-compose.yml -f docker-compose.dev.yml -f ../velocache-loopback.yml up -d postgres redis app forecaster dashboard
docker compose -p velocache -f docker-compose.yml -f docker-compose.dev.yml -f ../velocache-loopback.yml ps
```

After the app is ready and the bindings are verified, run this example in Bash with `curl`. Enter the dev issuance credential at the hidden prompt. The issuer returns a plain bearer token with `Cache-Control: no-store`.

```bash
(
  set -e
  read -r -s -p 'Local dev issuance secret: ' dev_secret
  printf '\n'
  token=$(curl --fail --silent --show-error --request POST \
    --header "X-Dev-Secret: $dev_secret" \
    'http://localhost:8080/api/dev/token?tenantId=local-smoke')
  for request in 1 2; do
    curl --fail --silent --show-error \
      --header "Authorization: Bearer $token" \
      'http://localhost:8080/api/data?endpoint=%2Fapi%2Fdata'
    printf '\n'
  done
)
```

Both authenticated requests should return `200` with the same tenant-specific response. The response body alone cannot establish a cache hit. Staff cache counters for that tenant can show a miss and then a hit when starting with an empty key and healthy Redis. An unauthenticated request to the data route should return `401`. To turn off the issuer, reapply the standard loopback stack command without `-f docker-compose.dev.yml`. [Issuer source](../src/main/java/com/velocache/middleware/controller/DevTokenController.java) · [Data endpoint](../src/main/java/com/velocache/middleware/controller/DataController.java)

## Develop components directly

- **Java.** Use JDK 21, local PostgreSQL 17 with `velocache_db` owned by `velocache`, and Redis. Copy `src/main/resources/application.properties.example` to ignored `application.properties` in the same directory. Supply `POSTGRES_PASSWORD`, `VELOCACHE_JWT_SECRET` and, for staff access, `VELOCACHE_OPS_KEY` to the Java process. Launch the app from the repository root. The Compose build packages the example properties and injects runtime overrides.
- **Forecaster.** Use Python 3.11 in an isolated environment. Install the simulator and forecaster dependencies with `python -m pip install -r simulator/requirements.txt -r forecaster/requirements.txt`. Start `python forecaster/run_forecaster_loop.py` from the repository root.
- **Dashboard.** Use Node 22 and run `npm ci`, then `npm run dev` in `dashboard/`. Stop the packaged dashboard first if it occupies port 5173. The frontend calls the API URL directly. See the [dashboard guide](../dashboard/README.md) for `VITE_API_BASE` and browser origins.

## Run tests

Java integration tests require Docker and provision disposable PostgreSQL and Redis Testcontainers. On Unix, install `unzip` before running the Maven Wrapper so it downloads the ZIP selected by the configured SHA-256 checksum. Run from the repository root.

```powershell
.\mvnw.cmd clean test
```

```sh
sh ./mvnw clean test
python -m unittest discover -s simulator -p "test*.py" -v
python -m unittest discover -s forecaster -p "test*.py" -v
```

Use the first command for Java on Windows and the shell wrapper on Linux. Both Python commands work on either platform. The [CI workflow](../.github/workflows/ci.yml) runs Java with Testcontainers and both Python suites.

## Stop the local project

Confirm the project name and services with `docker compose ps` using the same options you used for startup. Run `docker compose down` with those same options. For example, with both overlays:

```sh
docker compose -p velocache -f docker-compose.yml -f docker-compose.dev.yml -f ../velocache-loopback.yml down
```

Omit `--volumes` to preserve named volumes, including the PostgreSQL history volume and any retained MySQL volume. The bind-mounted forecasts remain on disk. To pause the project while retaining its containers, use `stop` instead of `down`.
