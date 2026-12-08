# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this repository is

An **OData v4.01 server and client** (Eclipse Fennec) that turns any EMF/Ecore model registered
as an OSGi service into a spec-conformant OData API — `$metadata`, queries, `$apply`, writes,
`$batch`, delta. No code generation, **no Olingo at runtime** (URI parser and batch splitter are
own ANTLR4-based code), plain Jakarta Servlet on the OSGi HTTP Whiteboard instead of Jakarta REST.

It is a **bnd workspace (bnd 7.2.1) built with Gradle**, Java 21. Each top-level
`org.eclipse.fennec.odata.*` folder is one bundle *and* one Gradle subproject; `cnf/` holds the
workspace config. `snapshot` is the integration branch (PRs target it); `main` releases.

## Build and test

```bash
./gradlew clean build testOSGi                 # full verification (what CI runs)
./gradlew :org.eclipse.fennec.odata.query:test # plain JUnit tests of one bundle
./gradlew :org.eclipse.fennec.odata.query:test --tests '*ODataQueryParserTest*'
./gradlew :org.eclipse.fennec.odata.itests:testOSGi            # OSGi e2e over real HTTP (Jetty12)
# bnd's testOSGi takes FULLY QUALIFIED class names (a glob silently selects nothing):
./gradlew :org.eclipse.fennec.odata.itests:testOSGi --tests 'org.eclipse.fennec.odata.itests.ODataHttpIntegrationTest'
./gradlew :org.eclipse.fennec.odata.metadata.tests:testOSGi    # whiteboard wiring itests
./gradlew perfTest   # @Tag("perf") scaling suites — excluded from `build`
./gradlew liveTest   # @Tag("live") interop against public services — manual only, never CI
```

- Plain JUnit tests live in each bundle's `test/` folder; OSGi integration tests are their own
  bundles (`…itests`, `…metadata.tests`) driven by a `test.bndrun`.
- **itests run against the bundle JARs.** After changing e.g. the servlet, build
  `:org.eclipse.fennec.odata.runtime:jar` first (or run a full `build`) or you test the old state.
- `check` also runs `jacocoTestCoverageVerification` against per-bundle coverage floors declared
  in the root `build.gradle` — deleting or disabling tests breaks the build on purpose. Generated
  code (`**/antlr/**`, EMF `src-gen`) is excluded from the measurement.
- `test` excludes the `perf` and `live` tags; `perfTest`/`liveTest` are registered for every
  subproject.

Running the demo service (shop model on `http://localhost:8080/odata/`):

```bash
./gradlew :org.eclipse.fennec.odata.example:resolve.example   # then Run OSGi on example.bndrun
```

`example-jpa.bndrun` is the same example over the JPA/H2 backend. See
`org.eclipse.fennec.odata.example/README.md` for a long list of ready-made `curl` calls.

Docs site (VitePress): `cd docs-site && npm install && npm run docs:dev`.

## Architecture

Authoritative, detailed description: **`docs/odata-architecture.md`** (German; bundle map, request
lifecycle, security defaults, hard-won gotchas) and the ADRs in `docs/decisions/`. The published
English manual is `docs/manual/` (configuration keys: `docs/manual/04-configuration.md`).

Request path, read side:

```
ODataRequestFilter (RequestLimits before any dispatch work)
  → ODataServlet  (catch-all /odata/*, routes /, /$metadata, /$batch, /$async/<id>, resource paths)
  → ODataQueryParser / ODataResourceParser  (ANTLR4 → typed OCL IR, $apply submodel)
  → QueryService / WriteService / … SPI  (persistence.api)  → backend
  → EntityShaper copies ($select/$expand/$levels) → ODataJson / XMI / CSDL
```

Bundle roles in short (16 bundles; `docs/odata-architecture.md` has the full table):

| Bundle | Role |
|---|---|
| `metadata`, `vocabularies` | attach the resolved CSDL profile as an `"odata"` aspect to each registered `EPackage`; OASIS vocabularies as EPackages |
| `csdl` | `OdataResolver` (EPackage + `@OData.*` → profile), Ecore↔EDM converters, `$metadata` XML/JSON, `CsdlXmlLoad` |
| `codec.json` | OData-JSON codec profile (`@odata.type`/`@odata.id`, `Edm.*` value formats, IEEE754) |
| `query`, `ocl.evaluator` | ANTLR4 grammar → OCL IR, resource-path parser, type resolver, LRU cache; the OData-neutral `OclEvaluator` (reference semantics, Kleene 3VL) |
| `persistence.api`, `operation.api`, `schema.api` | the SPIs: `QueryService`/`WriteService`/`MediaService`/`DeltaService`/`EntityRepository`, operation handlers, client schema registry |
| `persistence.inmemory` | reference READ backend (also the semantics oracle for differential tests) |
| `persistence.inmemory.write` | reference WRITE backend; separate bundle, opt-in, never on by default |
| `persistence` | backend-neutral command + repository backends over the Fennec persistence SPI (JPA and Mongo), full pushdown |
| `runtime` | `ODataServlet`, `ODataRequestFilter`, `RequestLimits`, `EntityShaper`, `ODataJson`, batch/async/delta dispatchers |
| `wire.api` | `WireProfile` SPI — OData dialects (e.g. OGC SensorThings) as configuration (ADR-0010) |
| `protocol.api` | constants only: the OData versions this server implements, their canonical OASIS spec IRIs, the conformance level — plus the matching `odata.versions`/`odata.conforms.to`/`odata.conformance.level` servlet service properties (ADR-0012) |
| `client` | `ODataClient` + fluent `EntitySetRequest`, reads foreign `$metadata` through the same CSDL read path |

### Invariants that must not be broken

- **The typed OCL IR is the only query path.** No string concatenation into backends; unknown
  properties/functions → 400. Entity keys are *built* as a literal AST, never expression-parsed.
- **`$apply` is its own Ecore submodel** (`query/model/apply.ecore`), deliberately not pressed
  into OCL.
- **Backend pushdown is mandatory.** A translation gap throws `UnsupportedOperationException` →
  honest 501. Never silently filter in memory, never answer approximately.
- The in-memory `OclEvaluator` **defines** the reference semantics; differential tests hold the
  other IR engines against it.
- `CsdlXmlLoad.secureOptions()` is the **single** CSDL/EDMX load path (XXE hardening), including
  for foreign `$metadata` in the client.
- Serialization only ever sees `EntityShaper` **copies** (`EcoreUtil.Copier(true, false)`), never
  server originals.
- Key declaration is read in exactly one place (`OdataResolver`); OData-facing code takes the key
  from `ODataClassProfile.getKeyPropertyNames()`, backends from `EntityKeys`/`CompositeIds`.
  Do not re-derive keys by scanning `isID`.
- The runtime stays **dialect-free**: anything STA/vendor-specific belongs in a `WireProfile`.

## Conventions

- **License header**: EPL-2.0 header on every `.java` (see `.licenserc.yaml` for the exact text
  and the ignore list) plus the `Contributors:` line; `package-info.java` is exempt.
- **No `Bundle-Version` in a `bnd.bnd`** — the `fennec` bnd library derives it from `base-version`
  in `cnf/ext/fennec.bnd`. Project coordinates live once in `gradle.properties` and are imported
  into bnd.
- `-buildpath` entries use `;version=project` for workspace bundles and `;version=latest`
  otherwise; capability sets come from `-library:` (`fennec`, `fennecEMF`, `enableOSGi-Test`, …).
- **Generated code**: `src-gen` is owned *and wiped* by the fennecEMF `-generate` step, so the
  checked-in ANTLR parser lives in its own folder `src-gen-parser`; the regeneration command is in
  `org.eclipse.fennec.odata.query/bnd.bnd`. `generated/`, `bin/`, `bin_test/` are build output.
- **Commits**: Conventional Commits with a bundle scope and the issue number, e.g.
  `feat(wire): interval literals and comparisons between wire properties (#129)`. Branches are
  named `issueNNN_short_slug`.
- **Docs**: `docs/` is the source of truth; `docs-site/` publishes an explicit allowlist
  (`docs-site/guides.mjs`) — architecture notes, ADRs and conformance working notes stay
  unpublished. `docs/manual/` is English and published, the internal docs are German. Keep
  `docs/odata-conformance-status.md` honest when touching spec behaviour, and add an ADR under
  `docs/decisions/` for architecture decisions.
- Every spec claim should be traceable: the OASIS ABNF test cases are vendored per bundle
  (`org.eclipse.fennec.odata.query/testdata/`). The `reference/` and `testdata/` trees described
  in `docs/fennec-odata-workspace-layout.md` belong to an enclosing dev workspace and are **not**
  part of this checkout.

## Known traps (details in `docs/odata-architecture.md`, section "Erfahrungswissen")

- `generated/buildfiles` is the marker the bnd workspace repository uses to see a project's
  bundles; bnd `-generate` and IDE builds delete it, which makes bundles vanish from resolves. The
  root `build.gradle` keeps `jar` out of up-to-date state while the marker is missing — don't
  remove that guard.
- The query parser cache hands out **shared AST instances** (read-only contract). Embedding one in
  an EMF containment reparents it — copy first.
- `ODataServlet` caches resolved profiles per `EPackage` with no invalidation; tests that change a
  model's key must use a fresh `EPackage`.
- The servlet container recycles request/response once the accepting thread returns — async work
  runs on a snapshot, and the `METADATA_LEVEL`/`IEEE754` ThreadLocals must travel explicitly.
- `EcorePackage.Literals.EOBJECT.isSuperTypeOf(…)` does not hold for dynamic EClasses.
