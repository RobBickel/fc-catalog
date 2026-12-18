# fc-catalog testing

| Layer | Tool | What | Gate |
|---|---|---|---|
| Unit | kotlin.test | Workflow transitions and auto-publish gates | PR |
| API | Ktor test host + MemoryStore | Home shows only published titles; unpublished/taken-down titles 404; admin token required; workflow 409s; rails order; seed loads once. `/v1/home` validated against `fc-contracts/openapi/catalog.yaml`'s Home schema | PR |
| Integration | Testcontainers (Postgres 17) | The same store behaviour suite against MemoryStore and PostgresStore, so the in-memory store can't drift | PR |
| Contract | Newman (`postman/`) | Read and admin API against the running fat jar on real Postgres (CI service container) | PR |
| E2E | — | No UI here; apps' E2E (fc-roku) exercise it | — |
| Load | k6 (`load/home.js`) | `/v1/home`, the per-launch hot path; error-rate and check thresholds on PRs, 10 min nightly | PR (smoke), nightly |

Docker Engine 29 rejects Testcontainers 1.x's default Docker API version; `src/test/resources/docker-java.properties`
pins `api.version=1.44`. On macOS the test task points `DOCKER_HOST` at Docker Desktop's socket when needed.
