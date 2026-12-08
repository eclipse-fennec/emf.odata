# Server

The server is a catch-all servlet (`ODataServlet`) registered on the OSGi HTTP Whiteboard.
It turns Ecore `EPackage`s into an OData v4.01 service. Unconfigured it serves one service
root at `/odata/*` describing every registered package; a configuration mounts a root at
its own pattern, on one named HTTP runtime, publishing one selected model — several roots
per runtime are the ordinary shape (see [Service roots](/guides/04-configuration#service-roots--published-model)).

## Running

The `org.eclipse.fennec.odata.example` bundle is a runnable demo (a shop model with
programmatic demo data). Its resolved `example.bndrun` starts an HTTP server on port 8080:

```bash
# from the workspace root, after a build
./gradlew :org.eclipse.fennec.odata.example:export.example
java -jar org.eclipse.fennec.odata.example/generated/distributions/executable/example.jar
```

A minimal wiring needs three things in the OSGi runtime:

1. one or more **`EPackage` services** (your model),
2. a **`MetadataService`** (from `emf.osgi.metadata`) plus the `ODataMetadataHandler`,
3. a **`QueryService`** backend: in-memory (over `EntityRepository` services), the command
   backend over a Fennec persistence unit, or the repository backend over an
   emf.persistence-jpa `ReadRepository` facade.

The servlet binds them via Declarative Services; the persistence backends advertise the
service property `fennec.odata.backend=command` / `fennec.odata.backend=repository`. For each
entity type the servlet asks the bound backends in **`service.ranking` order** (highest first)
and takes the first whose `supports(type)` answers yes. The in-memory reference backend claims
every keyed class of every registered `EPackage`, so a persistence backend deployed next to
it must either be ranked above it (`service.ranking` in its configuration) or the in-memory
bundle left out of the runtime.

## Service roots

One servlet configuration is one OData service root ([OData-Protocol] §3: any URL the
provider chooses). Without configuration a single root serves at `/odata/*` on every HTTP
whiteboard runtime and its `$metadata` has one schema per registered `EPackage`. A **factory
configuration** of PID `org.eclipse.fennec.odata.servlet` creates one root per configuration:

- `osgi.http.whiteboard.servlet.pattern` — where it is mounted (replaces `/odata/*`);
- `osgi.http.whiteboard.target` / `osgi.http.whiteboard.context.select` — which HTTP runtime
  and servlet context it binds to (standard whiteboard properties, passed through);
- `odata.model.packages` / `odata.model.entitysets` — the model it publishes: only the listed
  nsURIs become schemas, only the listed classes become entity sets (renamed on request),
  and a set outside the list is a 404, not a leak of the wider runtime. With an entity-set
  list, `$metadata` describes only the types these sets lead to, not the whole package
  ([what `$metadata` describes](/guides/04-configuration#what-metadata-describes)).

As soon as factory configurations exist, the unconfigured default root is gone — a runtime
that configures its roots gets exactly those. The request-limits filter follows the same
pattern under `org.eclipse.fennec.odata.request.filter`. Keys and an example are in
[Configuration & Security](/guides/04-configuration#service-roots--published-model).

## Endpoints

| Path | Result |
|---|---|
| `GET /odata/` | service document |
| `GET /odata/$metadata` | CSDL XML (default) or **CSDL JSON** via `$format=json` / `Accept: application/json` (multi-schema; `Core.ODataVersions` + Capabilities annotations) |
| `GET /odata/{Set}` | entity collection |
| `GET /odata/{Set}({key})` | single entity by key |
| `GET /odata/{Set}({key})/{nav}` | navigation (entity or collection) |
| `GET /odata/{Set}({key})/{prop}/$value` | raw property/enum value |
| `GET /odata/{Set}[({key})[/{nav}]]/$ref` | entity reference(s) — ids only; on a set with `$filter`/`$search`/`$orderby`/`$top`/`$skip`/`$count`, pushed down like the set |
| `GET /odata/{Set}/$count`, `…/{nav}/$count` | count (honours `$filter`) |
| `GET /odata/{Set}(k1=v1,k2=v2)` | composite / named key predicate |
| `GET /odata/{Set}/{key}` | key-as-segment (4.01 MAY; properties win on ambiguity) |
| `GET /odata/{Set}(@k)?@k=…` | key alias (value from a query parameter) |
| `GET /odata/{Set}/{Ns.Type}` | derived-type cast segment |
| `GET /odata/{Set}?$deltatoken=…` | delta link — changes since the token (see **Change tracking**) |
| `GET /odata/$entity?$id=…` | the entity that id addresses — the keyed response, for a key a URL cannot carry |
| `POST /odata/$batch` | batch — OData JSON (4.01) **and** multipart/mixed (4.0) |

### Addressing an entity by its id

`GET /$entity?$id=<entity-id>` ([OData-URL] §4.3.4, [OData-Protocol] §11.2.9) answers exactly
what `Set(key)` answers — same body, ETag, `#Set/$entity` context, same `404`. It exists for
keys the keyed URL **cannot carry**: OData requires a `/` inside a key literal to be
percent-encoded, and a servlet container with default URI compliance (Jetty 12) rejects
`Dataset('http%3A%2F%2F…')` as an ambiguous path separator before the servlet sees it. In the
query string `/` and `:` need no encoding and no compliance check applies.

```
GET /odata/$entity?$id=Dataset('http://host/dcat/datasets/air')
GET /odata/$entity/Ns.Dataset?$id=Dataset('…')&$select=title
```

- `$id` is **mandatory** and may be absolute, root-relative or relative to the service root;
  key-as-segment works, and the `$`-less spelling `?id=` is grammatical too.
- `$select`/`$expand` need the **cast form** — the ABNF allows no shaping without it, so the
  uncast request takes `$id` and `$format` alone. The cast also checks the instance: an entity
  that is not of that type is a `404`.
- Under `odata.entity.id=key` the id is the model's own IRI, which names no entity set, so that
  form resolves only with the cast to say which set it belongs to.
- `$crossjoin` and `$all` remain `501`.

### Entity-ids

An entity has exactly one entity-id ([OData-Protocol] §4.1), and every place that names one —
`$ref`, `@odata.id` under `odata.metadata=full`, the `@id` of a delta removal, the
`OData-EntityId` of a create — carries that same value. Which form it takes is a property of
the service root, set with `odata.entity.id`:

| | `canonical` (default) | `key` |
|---|---|---|
| entity-id | the canonical URL `Set(key)` | the model's own IRI key |
| `GET Set/$ref` | `{"@odata.id":"Dataset('http%3A%2F%2Fex.org%2Fair')"}` | `{"@odata.id":"http://ex.org/air"}` |
| `odata.metadata=minimal` (the default) | no `@odata.id` — it is computable from the context URL | `@odata.id` on **every** entity: [OData-JSON] §4.5.8 requires it as soon as the entity-id is not the canonical URL |
| `OData-EntityId` of a create | the edit URL | the IRI |

`key` applies **per entity**: it needs a single string key whose value is an absolute IRI,
because §4.1 requires an entity-id to *be* an IRI — a plain key such as `p1` keeps the
canonical URL, so a model in which only some types are IRI-keyed stays correct. `Location`
is always the edit URL, canonical and percent-encoded, whatever form the entity-id takes.

Key values in an emitted URL are percent-encoded (`/`, `:`, `#`, `%` and a space are no
`pchar`), with the single quote left doubled as [OData-URL] §4.3.4 spells it. The service
accepts both the encoded and the unencoded spelling on the way back in.

## Query options

```
GET /odata/Product?$filter=price lt 3.00 and startswith(name,'M')
                  &$orderby=price desc,name
                  &$select=name,price&$expand=category($filter=active eq true)
                  &$top=10&$skip=20&$count=true
```

| Option | Notes |
|---|---|
| `$filter` | full expression surface → OCL IR (see below) |
| `$orderby` | multi-key, `asc`/`desc` |
| `$top` / `$skip` | with a `$top` ceiling and server-driven paging (`@odata.nextLink`) — on entity sets, navigation collections (`Set(k)/nav`, also with `$count`) and expanded collections (`nav@odata.nextLink` when `$top` cut the expansion) |
| `$count` | `$count=true` inline, the `/$count` segment, filtered/searched counts in expressions (`$count($filter=…)`, `$count($search=…)`) |
| `$select` | nested `$select` plus `$filter`/`$search`/`$orderby`/`$top`/`$skip`/`$count` on selected collections (nav collections against the target type, primitive collections via `$it`) |
| `$expand` | nested `$filter`/`$search`/`$orderby`/`$top`/`$skip`/`$count`, **`$levels`** on self-recursive navigations (1..8 or `max`), **`nav/$ref`** reference expansion, **cast-in-expand** `nav/Ns.Type`, nested **`$select`** and **`$expand`** at any depth (`Datastreams($select=name;$expand=Observations($top=1))`, counts at every level); `$compute` and `nav/$ref` inside `$expand` → 501 |
| `$search` | free-text, **case-insensitive**, pushed to the backend (a `contains` OR-chain over the type's string properties; `$filter` comparisons stay case-sensitive per OData semantics) |
| `$compute` | server-computed properties (`price mul 1.19 as gross`) |
| `$apply` | aggregation (see below) |
| `$format` | `json` (default), `xml` (EMF XMI) |
| `$deltatoken` | follows a delta link (see **Change tracking** below) |
| `odata.metadata=full`/`none` | via `Accept`/`$format` → per-entity `@odata.type` (`#Namespace.Type`, the spelling `$metadata` uses) and `@odata.id`, resp. no context/discriminators at all (default `minimal`) |
| `IEEE754Compatible=true` | via `Accept`/`$format` → Int64/Decimal values, `@odata.count` and `$apply` rows as strings; echoed in the Content-Type |
| `@name` | 4.01 parameter aliases referenced from `$filter`/`$orderby` |

**`$filter` surface:** comparison/logical/arithmetic operators (`eq ne gt ge lt le`,
`and or not`, `add sub mul div mod`, `divby`, unary minus), string functions
(`contains`/`startswith`/`endswith`/`tolower`/`toupper`/`trim`/`length`/`indexof`/`substring`/`concat`),
date functions (`year`…`second`), rounding functions (`round`/`floor`/`ceiling`), `in` (incl. the JSON-array form), lambdas (`any`/`all`),
`cast`/`isof` (also inside expression paths), `$count` on collection paths (incl. filtered
`$count($filter=…)`), bound functions in member paths, `$it`/`$this`, and typed literals
(Date/DateTimeOffset/TimeOfDay/Guid/Duration/enum incl. flags, `NaN`/`INF`, `binary'…'`).
Operator and function names are case-insensitive (4.01).

**`$apply`:**

```
GET /odata/Product?$apply=groupby((category/name),aggregate(price with sum as Total))
```

Transformations: `groupby` (incl. `rollup` grouping sets), `aggregate`
(`sum`/`min`/`max`/`average`/`countdistinct`/`$count`), `compute`, `filter`,
`topcount`/`topsum`/`toppercent`/`bottom*`, `concat`, `top`/`skip`, `orderby`, `identity`
(in-memory; the command and repository backends push `groupby`/`aggregate`/`filter`/`compute`/
`topcount`/`bottomcount`/`identity` down and answer 501 for the rest). It combines with
`$filter`/`$orderby`/`$skip`/`$top`/`$count`, which run *after* the pipeline (aggregate/compute
aliases are in scope).

`$metadata` announces what the backends execute with `Aggregation.ApplySupported`
(`Transformations`, `Rollup`), taken from `QueryService.applySupport()`: on the container when all
published sets' backends agree, otherwise on each set whose backend runs `$apply`. A backend that
reports nothing gets no annotation. The announcement is coarse — a listed transformation can still
answer 501 in a position its backend does not support (e.g. `compute` before a grouping on the
command backend).

## Write (Updatable Service)

```
POST   /odata/Product                        # 201 + Location + created entity; deep insert
PATCH  /odata/Product('p1')                  # merge (204); If-Match required if it exists
PUT    /odata/Product('p1')                  # replace (204)
DELETE /odata/Product('p1')                  # 204 / 404; If-Match required
POST   /odata/Product('p1')/reviews/$ref     # add a reference (collection nav)
PUT    /odata/Product('p1')/category/$ref    # set a reference (single nav)
DELETE /odata/Product('p1')/category/$ref    # clear / remove
```

- **Deep insert** rides along in the POST body: containment children, and new entities in
  non-containment navigations ([OData-Protocol] 11.4.2.2). A nested value **without** its key
  is created — a single-valued one before the entity and referenced by key, collection members
  after it, inside the navigation (or with their back reference, when the navigation has a
  single-valued opposite). A nested value **with** its key references an existing entity (next
  point). Atomic when the backend is transactional; inside a `$batch` atomicity group it joins
  that transaction. Deeper new entities nest up to `odata.max.nesting.depth`.
- **`@odata.bind`**: a `"nav@odata.bind": "Category('c1')"` member links to an existing entity; it is extracted and validated before the codec sees the body, then applied as a reference operation after the write (entity level only).
- **Reference targets** (`{"@odata.id": …}`, `nav@odata.bind`, `DELETE …/$ref?$id=`) may be absolute (`http://host/odata/Category('c1')`) or relative to the service root (`Category('c1')`), and key-as-segment (`Category/c1`) is accepted here as everywhere else. Only the **service root** is stripped, so a key that itself contains `/` or `:` — an IRI key — survives; a URL below a different root is a `400`. A target carried in a **body** is percent-decoded once (`Category('http%3A%2F%2Fex.org%2Fa')` and `Category('http://ex.org/a')` name the same entity), while `$id` reaches the service already decoded from the container. Under `odata.entity.id=key` an absolute IRI that is no path of this service is read as the target's key value, so the entity-ids such a root publishes come back unchanged.
- **Nested non-containment members with a key** (`"category": {"id": "c1"}`) reference an EXISTING entity: the backend binds the store row; an unknown target is a `400`. An omitted navigation keeps its binding under `PATCH` and `PUT` alike (PUT replace covers structural properties only, Protocol §11.4.3).
- **ETags / If-Match**: weak ETags (SHA-256 over the serialized state) on single-entity GET; updates/deletes of existing entities require `If-Match` → `428`/`412`.
- **`Prefer: return=minimal`** answers a create with `204` (headers only) and an update with `204`; **`return=representation`** returns the full entity (`201`/`200`). The honoured choice is echoed in `Preference-Applied`.
- **Composite keys**: entity-level `PATCH`/`PUT`/`DELETE` accept compound predicates (`(k1=v1,k2=v2)`, all key properties named); below-entity composite writes answer 501. Key literals whose form contradicts the key type (quoted vs. numeric) are rejected with 400.
  A multi-part key is **declared once on the entity type**, since Ecore allows at most one `iD="true"` attribute (`validateEClass_AtMostOneID`):

  ```xml
  <eClassifiers xsi:type="ecore:EClass" name="RegionCode">
    <eAnnotations source="http://eclipse.org/fennec/persistence/1.0">
      <details key="idFeatures" value="countryCode,regionCode"/>
    </eAnnotations>
    ...
  ```

  The listed order is the canonical key order — it drives the `<Key>` element in `$metadata`, the
  `@odata.id` of an entity, its `Location` header, and the key fragment the backends store. See
  [Modelling keys](/guides/01-architecture#modelling-keys) for the single-key case and the older
  `@OData.Key` form.
- Guards: `415` (non-JSON), `413` (body limit), `400` (empty/malformed), `405` (wrong target / no `WriteService`), `409` (conflict).
  A conflict is either a `POST` whose key already exists, or a `DELETE` of an entity that a
  non-containment reference still points at — the backends refuse that, and the client's way out
  is to delete or re-point the referrer first. An entity referencing itself is refused for the
  same reason.

## Batch

`POST /odata/$batch` accepts **both** wire forms and answers in kind: the OData **JSON** batch
(4.01 — `requests` array with `dependsOn` and `atomicityGroup`) and **multipart/mixed** (4.0 —
the format SAP-era clients speak; change sets map onto the same transactional atomicity
groups, `Content-ID` correlates the responses). Sub-requests dispatch through the normal
pipeline, so every feature behaves exactly as in a direct call.

## Wire profiles

An OData dialect such as OGC SensorThings API differs from OData on the wire, not in the query
language. A root can speak such a dialect through a `WireProfile` service
(`org.eclipse.fennec.odata.wire.api`, ADR-0010): the profile is registered with the service
property `odata.wire.profile=<name>`, and a root binds exactly one profile through its static
reference `wireProfile`. The root configuration selects it with the target filter
`wireProfile.target`, e.g. `(odata.wire.profile=sta)`. Without a target the root binds the plain
OData profile (`odata.wire.profile=odata`, registered by the runtime) and nothing changes. A
root whose target matches no profile does not start — it never falls back to plain OData. Give
the request filter of the root (`org.eclipse.fennec.odata.request.filter`) the same target, so
its errors are written in the same dialect.

What a profile decides:

- the names of the control information (`ControlNames`): context URL, type discriminator,
  count and next link — `null` leaves one out — plus what OData does not have: the key value
  as a control member (`@iot.id`), an absolute self link (`@iot.selfLink`) and one navigation
  link per navigation property (`<Nav>@iot.navigationLink`)
- whether the key stays a body property, and the key literal in links
- whether links are absolute (`absoluteLinks()`; OData keeps them relative)
- the member of a property value (`propertyMember`): OData writes `{"value":…}` and a complex
  value as the body, SensorThings names it after the property (`GET Things(1)/name` →
  `{"name":…}`)
- the key in request bodies: the profile's key value name (`@iot.id`) is the key wherever it
  stands — `{"@iot.id":5}` in a navigation links the existing entity, a nested entity without
  it is created (deep insert, see Writes); for a single key only, and it must agree with the
  key property when both are sent
- whether `$value` also addresses a structured property (`structuredRawValue()`): OData answers
  400 for a complex value or a collection, SensorThings writes its JSON
  (`GET Datastreams(1)/unitOfMeasurement/$value` → `{"name":…,"symbol":…}`); an entity has no
  `$value` either way
- the root document and the error body

Under `$select` the control information behaves like properties, as in the SensorThings
reference implementation FROST: the key value comes with a selected key (`$select=id`), the
self link with its own name (`$select=@iot.selfLink`), a navigation link with a selected
navigation — being expanded is not enough. An entity reference (`$ref`, `$expand=nav/$ref`) is
the profile's self link when it has one (`{"@iot.selfLink":"https://…/Things(1)"}`), else
`@odata.id`. `$metadata`, the query options and writes stay
OData; the ETag is computed over the OData form, so it does not depend on the wire.

Absolute links need the base URL of the root: `odata.base.url` if configured, else the request.
Behind a reverse proxy, let the HTTP container rewrite the request — for Felix HTTP Jetty
`org.apache.felix.proxy.load.balancer.connection.enable=true`, which reads `Forwarded` and
`X-Forwarded-*` for every servlet. A proxy that also moves the path needs `odata.base.url`, or
`odata.forwarded.trust=true` on the root: then the root reads `X-Forwarded-Host/Proto/Prefix`
itself (syntax-checked, first value of a list). Never trust the headers without a proxy that
overwrites them — any client could choose the host of every link.

```json
"org.eclipse.fennec.odata.servlet~sta": {
  "osgi.http.whiteboard.servlet.pattern": "/sta/v1.1/*",
  "wireProfile.target": "(odata.wire.profile=sta)",
  "odata.base.url": "https://example.org/sta/v1.1"
},
"org.eclipse.fennec.odata.request.filter~sta": {
  "osgi.http.whiteboard.filter.pattern": "/sta/v1.1/*",
  "wireProfile.target": "(odata.wire.profile=sta)"
}
```

### Wire properties

A dialect may show model attributes as one property: SensorThings writes `phenomenonTime` as
`"start/end"` over two date attributes, and `result` as whichever of a number, a boolean and a
text attribute is set. The profile hands the runtime a `WireMapping` (`mapping()`, EMF model
`https://eclipse.org/fennec/odata/wire/mapping/1.0`): per type, `WireProperty` entries with the
wire name and the model attributes they stand for, the *parts*. What a property means is the
profile's `WirePropertyHandler` (`handler(property)`) — the runtime knows no dialect semantics:

| Handler method | Used for |
|---|---|
| `write(entity)` | the JSON value (string, number, boolean or `null`) in entities, `$expand`, `GET …/prop`, `/$value` |
| `read(value)` | the part values from a write (POST, PUT, PATCH, `PUT …/prop`) |
| `compare(op, operandKind)` | a `$filter` comparison, as a `WireCondition` over the parts |
| `compare(op, otherProperty)` | a comparison with another wire property (`phenomenonTime lt validTime`); default 501 |
| `operandOf(function)` | the part a function or arithmetic operator works on (`year(…)`, `length(…)`, `add`) |
| `orderBy()` | the `$orderby` keys |

The runtime does the rest, for the root of that profile only — a plain OData root of the same
model sees the attributes as they are:

- the wire name replaces the parts in the payload, `$select` (which loads the parts) and
  `$expand`; the parts are not addressable (400)
- a comparison is turned so the property is on the left, `in` becomes `eq` comparisons, and the
  handler's condition — which can name only the parts and the other operand — is pushed down
  to the backend like any filter; nothing is filtered or sorted in memory
- a merge (PATCH) that clears a part is written as a replace of the current state
- two wire properties compare through the left one's handler, whose condition may name the
  parts of both; wire properties in `$apply` answer 501; a handler answers 400 with
  `IllegalArgumentException` and 501 with `UnsupportedOperationException`
- an **interval literal** `start/end` (two DateTimeOffsets, not OData) is accepted only as the
  operand of a wire property (`OperandKind.INTERVAL`); the handler compares parts with its
  bounds (`WireCondition.compare(part, op, Bound.START)`). Anywhere else it is a 400
- the ETag stays over the model attributes; `$metadata` still shows the model

JSON-valued properties — a string attribute holding JSON text, such as the SensorThings
`properties`, `parameters`, `location` and `feature` — take the stock handler
`JsonTextHandler`: the value is the JSON object or array itself on the wire (`WireJson`),
checked before it goes into a response, and a write must send an object or an array. Such a
property is neither filterable (501) nor sortable.

A mapping the runtime cannot serve — a part that is no attribute of the type, a property
without parts or handler, a name used twice — fails the root when it activates. The profile's
key value name (`@iot.id`) is an alias of a single key in `$filter`, `$orderby` and `$select`.

## Operations

Registered via the `ODataOperationHandler` SPI: unbound **function imports**
(`GET Name(p=…)`), unbound **action imports** (`POST Name` with a JSON body), **bound
functions** (`GET Set(key)/Ns.Func(p=…)`) and **bound actions** (`POST Set(key)/Ns.Action`
with the parameters in the JSON body).

## Singletons

Container singletons ([OData-CSDL] 13.5) are declared with an `EPackage` annotation
(source `https://eclipse.org/fennec/odata/singletons`, detail `singletonName → EClass name`).
They are emitted as `<Singleton>` in `$metadata`, listed in the service document, and served at
`GET /<name>` — the backend supplies the single instance through `QueryService.singleton(type,
name)` (a backend without that capability yields 501; a missing instance is 404). A path below a
singleton (`GET /Me/nav`) walks from that instance.

## Media entities

An entity type annotated `@OData.HasStream` is a media entity ([OData-Protocol] 11.2.4): its
binary stream is served at `GET Set(key)/$value` (with its media content type) and replaced with
`PUT Set(key)/$value` (raw body, any content type, If-Match applies, body-size limit enforced).
The stream comes from the `MediaService` SPI — a type without a media backend answers 501, a
missing entity or stream 404. The in-memory backend is the reference implementation.

## Change tracking

A client that sends `Prefer: odata.track-changes` on a collection GET receives — when the
addressed type's backend implements the `DeltaService` SPI — a `Preference-Applied` header and an
`@odata.deltaLink` in place of the next link on the last page ([OData-Protocol] 11.3). The delta
link is **self-describing**: it re-encodes the defining query's `$filter`/`$search`/`$select`/
`$compute` and `@`-aliases around an opaque `$deltatoken`, so the server keeps no per-client state.

Following the link (`GET Set?$deltatoken=…`) yields a delta payload: added/changed entities with
their current state, deleted entities as 4.01 `@removed` objects (or the 4.0 `#Set/$deletedEntity`
form for a client pinned to `OData-MaxVersion: 4.0`), and a fresh delta link. Membership follows
the defining query — an entity that changed and no longer matches the filter is reported as
removed with `reason="changed"`. An aged-out token answers **410 Gone** with the refetch URL in
`Location`; appending any other query option to a delta link is a 400.

BOTH backends implement the SPI with a bounded, transaction-aware change journal (rolled-back
`$batch` change sets never surface). The journals are service-layer: only writes through the
SPI are tracked — direct database changes bypass the JPA journal. JPA answers a delta with ONE
pushed-down membership query (`defining filter AND key IN (touched keys)`).

**Expanded defining queries** (4.01 clients, in-memory backend): membership and member changes
inside an expanded navigation report the OWNER, and the delta serializes it with the FULL
current representation of the expanded navigation — the spec-legal alternative to nested
`nav@delta`. 4.0 clients keep the preference unapplied (4.0 requires flattened deltas).

**Collection updates**: `PATCH Set` with a `"@context":"#$delta"` payload applies upserts and
`@removed` deletes in one request — all-or-nothing on transactional backends. 501: 4.0 link
objects, nested `nav@delta`, `@odata.bind`, `continue-on-error`.

`Prefer: maxpagesize` pages a delta response server-driven (a truncated window continues via
`@odata.nextLink`, the final page carries the delta link); `GET Set/$count?$deltatoken=…`
answers the number of changes. `$metadata` advertises the actual support via a
`Capabilities.ChangeTracking` annotation on the container.

## Asynchronous responses

`Prefer: respond-async` ([OData-Protocol] 11.6) answers **202 Accepted** immediately with a
`Location` status monitor — the request executes on a background worker (one Java 21 virtual
thread per request). Polling the monitor returns **202** while the execution is still
running, then the result exactly once as an `application/http` message (after that: 404).
`DELETE` on the monitor cancels: a still-running execution is interrupted (best effort) and
the result is discarded. Bounded LRU parking (unclaimed monitors age out, cancelled).

## What the service says it implements

The versions a root implements are the server's own fact, and it states them in three
places that cannot drift apart — they are all read from one constant class,
`ODataVersions` in `org.eclipse.fennec.odata.protocol.api`:

- on the wire: `OData-Version: 4.01` unless the client pins `OData-MaxVersion: 4.0`, and a
  **400** for any other `OData-MaxVersion` ([OData-Protocol] 8.1.5/8.2.6);
- in `$metadata`: `Org.OData.Core.V1.ODataVersions = "4.0 4.01"` and
  `Org.OData.Capabilities.V1.ConformanceLevel = Advanced` on the entity container;
- in the OSGi service registry, as properties of every servlet registration:

| Service property | Value |
|---|---|
| `odata.versions` | `String[] { "4.0", "4.01" }` |
| `odata.conforms.to` | `String[]` of the canonical OASIS specification IRIs — what a DCAT catalogue puts in `dct:conformsTo` |
| `odata.conformance.level` | `Advanced` |

An in-process consumer therefore has two ways to learn this without fetching `$metadata`
over HTTP. Either read the constants:

```java
List<String> versions = ODataVersions.SUPPORTED;            // [4.0, 4.01]
List<String> iris     = ODataVersions.SPECIFICATIONS;       // the dct:conformsTo values
String       iri      = ODataVersions.specification("4.01").orElseThrow();
```

…or read them per service root from the registry, with no package dependency at all — the
same registration carries `osgi.http.whiteboard.servlet.pattern`, so the facts can be
attributed to the root they belong to:

```java
ServiceReference<?>[] roots = context.getServiceReferences(
        "jakarta.servlet.Servlet", "(odata.versions=*)");
String[] conformsTo = (String[]) roots[0].getProperty("odata.conforms.to");
```

**One caveat, and what the server does about it.** Component properties rank below
Configuration Admin in the OSGi property precedence ([OSGi Cmpn] 112.6), so a configuration
of `org.eclipse.fennec.odata.servlet` carrying one of these three keys replaces the service
property — and changes nothing about the versions the server negotiates or writes into
`$metadata`. The root would then tell a consumer something it does not do, which matters
most for exactly the consumer these properties exist for: the one building a public
catalogue entry.

The server cannot refuse the override (DS gives configuration that precedence by
specification, and that is right), so it detects it instead: on activation each of the
three is compared against what the server implements, and a mismatch is logged as a
**warning** naming the key, the configured value and the implemented one.

```
WARNING  configuration overrides the service property 'odata.versions': it now says
         [4.0], but this server implements [4.0, 4.01] on the wire and in $metadata. …
```

Restating a fact in a different shape is not a mismatch — `"4.0 4.01"`, `"4.0,4.01"`, a
`String[]` and a `Collection` all compare equal. The check is reusable by any server that
publishes the same properties: `ODataVersions.overrides(componentProperties)` returns the
contradicted facts, each with a ready `describe()` message.

Watch for this when a deployment passes its own `odata.*` keys through into the servlet's
factory configuration — `odata.conforms.to` on a DCAT **publication** PID is a supported
way to state something else in a catalogue, while the same key on the **servlet** PID makes
the server misreport itself.

## Backend configuration

| Setting | PID | Default |
|---|---|---|
| File repository directory | `org.eclipse.fennec.odata.repository.file` (`directory`) | — |
| Command backend: persistence unit URI, served packages, page cap | `org.eclipse.fennec.odata.persistence.command` (`backend.uri`, `emf.nsURIs`, `max.page.size`) | —, all, 1000 |
| Repository backend: the `ReadRepository` to serve, served packages, page cap | `org.eclipse.fennec.odata.persistence.repository` (`repository.target=(persistence.repository.id=…)`, `emf.nsURIs`, `max.page.size`) | —, all, 1000 |

See [Configuration & Security](/guides/04-configuration) for the servlet limits and
security defaults, and the [feature matrix](/guides/06-feature-matrix) for the full spec
coverage.
