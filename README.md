# fc-catalog

The catalog service (docs/architecture.md §6 in the hub): the source of truth for titles, their workflow status and
history, and rails. Apps read published titles; admins (and, next, `fc-ingest`) write.

| API | Spec | Who |
|---|---|---|
| `GET /v1/home`, `GET /v1/titles/{id}`, `GET /v1/artwork/...` | `fc-contracts/openapi/catalog.yaml` | Apps. Published titles only. |
| `/admin/v1/titles`, `/transitions`, `/history`, `/rails` | `fc-contracts/openapi/catalog-admin.yaml` | Admin token (stage 1); roles come with `fc-admin`. |

Workflow: `received → processing → in_review → approved → published ⇄ unpublished`, with `failed`, `rejected` and
`taken_down` branches. Every transition is recorded with actor and reason. Postgres (Flyway migrations on start).

```sh
docker run -d --name fc-catalog-pg -e POSTGRES_USER=catalog -e POSTGRES_DB=catalog -e POSTGRES_PASSWORD=… -p 127.0.0.1:5433:5432 postgres:17-alpine
CATALOG_ENV=dev CATALOG_DB_URL=jdbc:postgresql://127.0.0.1:5433/catalog CATALOG_DB_PASSWORD=… \
  CATALOG_SEED_FILE=../fc-contracts/fixtures/home.json CATALOG_ASSETS_DIR=../fc-contracts/fixtures ./gradlew run   # :8097
./gradlew test                                   # unit, API, and Postgres integration (Testcontainers)
newman run postman/fc-catalog.postman_collection.json
k6 run load/home.js
```

| Env var | Default | Notes |
|---|---|---|
| `CATALOG_ADMIN_TOKEN` | dev token only when `CATALOG_ENV=dev` | Required otherwise |
| `CATALOG_DB_URL`, `CATALOG_DB_USER`, `CATALOG_DB_PASSWORD` | in-memory store in dev | Postgres JDBC URL |
| `CATALOG_SEED_FILE` | none | A catalog document (`home.json` shape); loaded as published titles, once |
| `CATALOG_ASSETS_DIR` | none | Serves catalog-relative artwork under `/v1/`; production puts a CDN in front |
| `PORT` | 8097 | |
