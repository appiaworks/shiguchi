# Regenerating the UI screenshots

`capture.mjs` produces every PNG in `docs/images/` at `deviceScaleFactor` 2 (sharp on high-DPI pages),
from `samples/sample-jpa-backend`, so they only ever show the sample's catalogue (no real data, no tokens).
GraphiQL loads from esm.sh, so the capture needs internet.

| Image | Page | Viewport | Needs |
|---|---|---|---|
| `graphiql`, `swagger-ui` | `/graphiql`, `/swagger-ui/index.html` | 1280x800, light | the sample |
| `grpc-ui-home`, `-tree`, `-request`, `-invoke`, `-response` | gRPC console `/grpc-ui/` | 1180x800, dark | the ui starter, `SHIGUCHI_UI_ENABLED=true` |
| `grpc-ui-error` | console, `GetBook` with id 99 | 1180x800, dark | a backend with a `GetBook` method (the sample has only `ListBooks`; the shot is skipped without it) |
| `grpc-ui-relationships` | console, `ListBooks` output schema | 1280x800, dark | `REL_BASE_URL` pointing at a second gateway whose Library service declares relationships (skipped without it) |

1. `./gradlew publishToMavenLocal`, then in `samples/` run `sample-jpa-backend:bootRun` (port 8080 by default, so pass `BASE_URL`). For the console shots add the `shiguchi-ui-spring-boot4-starter` dependency temporarily and set `SHIGUCHI_UI_ENABLED=true` (this also makes `/graphiql` the console's page with the Authorize bar; otherwise the stock Spring GraphQL page is shot). On a machine with a Gradle mirror add `-I` an init script that puts `mavenLocal()` first. Revert the temporary dependency afterwards.
2. In a scratch directory: `npm i playwright && npx playwright install chromium`.
3. Copy `capture.mjs` next to that `node_modules` and run `OUT_DIR=<repo>/docs/images/ node capture.mjs` (`BASE_URL` for another port, `REL_BASE_URL` for the relationships shot).

The two stock pages use a 1280x800 light viewport and the console shots a dark one. Give each image alt text where it is referenced.
