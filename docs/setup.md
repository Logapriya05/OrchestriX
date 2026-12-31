# Setup in detail

The short version is in the [README](../README.md#run-it-locally).

## Run it locally

Prerequisites: Docker Desktop, JDK 21, Node 22.18+.

First choose a database password. There is no default, and Docker Compose stops with a message until it is set:

1. Copy `.env.example` to `.env` (git-ignored).
2. Set `ORCHESTRIX_DB_PASSWORD` in it, letters and digits only. For example `openssl rand -hex 24`, or in PowerShell `[guid]::NewGuid().ToString("N")`.

```bash
docker compose up -d db              # PostgreSQL only (256 MB limit)

# The backend does not read .env, so give its shell the same password (from the repository folder).
export ORCHESTRIX_DB_PASSWORD="$(sed -n 's/^ORCHESTRIX_DB_PASSWORD=//p' .env | tr -d '\r')"
# PowerShell: $env:ORCHESTRIX_DB_PASSWORD = (Select-String '^ORCHESTRIX_DB_PASSWORD=(.*)' .env).Matches[0].Groups[1].Value

cd backend
./mvnw spring-boot:run               # Windows: mvnw.cmd spring-boot:run   -> http://localhost:8080

cd ../frontend
npm install
npm run dev                          # -> http://localhost:5173
```

Docker Compose publishes every port on `127.0.0.1` only, so other computers cannot connect to them ([limits](known-limitations.md#the-compose-services-are-for-this-computer-only)).

**Did you use this project before 29 December 2026?** Your database volume still has the old password `orchestrix`, and a new value in `.env` does not
change it: the backend stops with `password authentication failed`. Follow [the two ways to fix it](runbook.md#a-database-volume-with-the-old-password).

The other defaults work without any setup and are for local use only. The settings are listed in `.env.example`. Docker
Compose reads them from `.env`, but a backend started with Maven does not, so export the ones you change in your shell. Anywhere other
people can reach it, set `ORCHESTRIX_JWT_SECRET` to your own long random string.

A new database has no accounts. Open the UI and choose **Create an account**; you become the ADMIN of your own workspace.

### Demo accounts

The scripts in `scripts/` and the examples in `docs/api-examples.md` use three demo accounts (password `orchestrix-demo`):
`admin@demo.local` (ADMIN), `member@demo.local` (MEMBER) and `outsider@demo.local` (ADMIN of a different workspace, for
isolation demos). Their password is public, so they are opt-in. Set this before the **first** start of an empty local database:

```bash
export ORCHESTRIX_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed      # PowerShell: $env:ORCHESTRIX_FLYWAY_LOCATIONS="classpath:db/migration,classpath:db/seed"
./mvnw spring-boot:run
```

- The `demo` profile of the hosted demo always loads them. `scripts/crash-demo.mjs` sets this by itself.
- **A database that already has them keeps them**, and they can still sign in. Starting without the setting deletes nothing.
  To get rid of them, start with an empty database, or disable them:
  `UPDATE users SET status = 'DISABLED' WHERE email IN ('admin@demo.local', 'member@demo.local', 'outsider@demo.local');`
- They cannot be added once other people have registered: the ids collide, the start fails, and nothing is changed.
  Remove the setting and it starts again.

To run everything in containers instead: `docker compose --profile app up --build`, then open http://localhost:8080.
The app container gets the settings listed in `docker-compose.yml` from `.env` or your shell; the shell wins, and a setting
found in neither keeps its default. Set API keys in your shell only. In the container they are ordinary environment
variables, not a secret store. Kafka settings are not passed, because the Compose broker tells its clients to connect to
`localhost:9092`, which does not work from inside that container.

Stop: `Ctrl+C` the backend and frontend, then `docker compose stop db`
(`docker compose down -v` also deletes the data volume).

## Tests

```bash
cd backend
./mvnw test                                    # unit tests, no database needed
./mvnw verify                                  # unit + integration tests (needs Docker running)
cd ../frontend && npm install && npm run lint && npm test && npm run build
cd .. && node scripts/compose-env-test.mjs     # settings that reach the Compose app container (needs Docker Compose 2.29.0+)
node scripts/smoke-test.mjs                    # end-to-end check against a running backend with the demo accounts
(cd frontend && npx playwright install chromium && E2E_URL=http://localhost:10000 npm run e2e)   # browser tests, needs the demo image running
node scripts/multi-instance-test.mjs --image orchestrix-app --kafka   # two API and two worker containers behind nginx
node scripts/reliability-test.mjs endurance --jar backend/target/*.jar --minutes 10   # load with planned failures (docs/reliability-report.md)
```

There are 412 backend tests: 116 unit tests and 296 integration tests on 31 December 2026. Integration tests start
real PostgreSQL and Kafka containers with Testcontainers. They include workers racing for the same task, expired leases,
late results, duplicate events and access across workspaces. Without Docker they are skipped, not failed. CI runs
everything on each pull request and on every push to `main`. A second workflow looks for known vulnerabilities on each pull request and every Monday ([what it covers](known-limitations.md#what-was-not-checked)). The frontend has 14 separate unit tests for the run
page (which task is next, where boxes and arrows go, and how long the page keeps refreshing) and for a changed account, and seven browser tests with Playwright, also in CI: sign-in and sign-out, publish and run, reject, retry and approve, a refused approval, a second workspace, and the Content-Security-Policy.
