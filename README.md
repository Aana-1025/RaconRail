# ReconRail

Compare saved sandbox payment evidence with an independent application expectation.

## Current status

The packaged Java application includes a public overview, a guide and an interactive example with fixed synthetic data. The default loopback preview runs without a database or identity provider.

With PostgreSQL and Keycloak configured, signed-in users can create private cases, submit two saved JSON artifacts, review accepted evidence, and run a reconciliation. Results show separate state, currency and amount findings with exact minor-unit values and links to accepted source records. Users can compare published runs, rerun a frozen input and configuration, view workspace usage, and archive or reopen a case.

Case deletion and account closure require independent recovery and journal adapters. Local synthetic checks cover those workflows with disposable services. Hosted readiness and backup retirement verification remain open. The project works with saved sandbox evidence and has no live payment integration.

## Build

Use Python 3, JDK 25 and Node 24 with npm 11. The Maven wrapper pins Maven 3.10.1. Set `JAVA_HOME` to the JDK directory and put Node and npm on `PATH`.

```powershell
./ops/rr.ps1 verify -Suite build -Task RR-02.2
```

On Linux:

```sh
python3 ops/run_commands.py --suite build --task RR-02.2
```

The build installs locked frontend dependencies with lifecycle scripts disabled, checks TypeScript, runs frontend and Java tests, and packages the static assets with the Java application. A manual Linux CI workflow defines the build, database and local authentication checks.

`preflight` checks tool versions. The dispatcher exits with code 2 for unavailable suites, including the full release suite `all`. It writes command results locally to `harness/evidence/commands`.

## Run

```sh
java -jar target/reconrail-0.1.0-SNAPSHOT.jar
```

Open [the local preview](http://127.0.0.1:8080/). Use `/guide` to learn the evidence workflow and `/example` to inspect the fixed synthetic sources.

## Design and contracts

See [product architecture](docs/product-architecture.md), the [API specification](docs/04-apis-integrations/openapi.json) and the [design tokens](docs/07-frontend/orbit-tokens.json). The specification also includes behavior that depends on deployment and recovery adapters.

See [third-party dependencies](THIRD_PARTY.md) for dependency and notice information.

## Database verification

With Docker running, fetch the pinned test image, then run the real PostgreSQL suite:

```sh
docker pull postgres@sha256:2ea8630df176ad090ec92136dee850397c5af8781e4bcf2e4162593691c61bbc
```

```powershell
./ops/rr.ps1 verify -Suite pg -Task RR-03
```

Linux: `python3 ops/run_commands.py --suite pg --task RR-03`. The suite creates its own disposable PostgreSQL18.7 container and synthetic databases, validates Flyway migrations and database integrity/security boundaries, then removes only that container. It requires Python3, Java25 and Docker access; the dispatcher also verifies the standard Node/npm prerequisites. No existing database is used. See [database foundation](docs/database.md).

## Reconciliation verification

The findings suite exercises disposable PostgreSQL, Keycloak, the packaged app and Chromium with a synthetic comparison whose expected findings are defined independently. Install the pinned Python packages in `ops/test-requirements.txt` and make the test images and Chromium available before running the suite.

```sh
python ops/run_commands.py --suite ui --task RR-13
```

See [codec boundaries and verification](docs/evidence-codecs.md) and [comparison rules](docs/comparison-evaluator.md) for the underlying contracts.

## Authentication

See [authentication configuration and limits](docs/authentication.md) for the explicit authentication profile, local integration command and session boundaries. Local synthetic checks do not establish hosted security or account-closure readiness.
