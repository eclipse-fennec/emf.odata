# Fennec OData – Architektur

Status: 2026-07-15, konsolidierter Ist-Stand (die frühere Änderungs-Chronik liegt in der
Git-Historie dieses Dokuments). Publizierte EN-Doku: `manual/` (GitHub Pages, u. a.
`06-feature-matrix.md`). Conformance-Nachweis: `odata-conformance-status.md`.
Offene Punkte: `odata-open-tasks.md` (intern gepflegt, nicht in diesem Repo).
Entscheidungen: `decisions/` (ADRs).
Beispiel/Einstieg: `org.eclipse.fennec.odata.example` (startbarer `example.bndrun`, Port 8080).

Conformance-Stand: **OData 4.0 und 4.01, Minimal bis Advanced, vollständig beansprucht**
(`ConformanceLevel=Advanced` im `$metadata`); einziger offener Spec-SHOULD ist die
`$crossjoin`-Engine (parst → 501).

## Big Picture

```
                HTTP (OSGi HTTP Whiteboard, z. B. Jetty12)
                               │
              ┌────────────────▼─────────────────┐
              │  ODataRequestFilter (Whiteboard)  │  RequestLimits VOR jeder Dispatch-Arbeit
              └────────────────┬─────────────────┘
              ┌────────────────▼─────────────────┐   Servlet statt Jakarta REST:
              │   ODataServlet (Catch-All /odata/*)│  Catch-All parst selbst — Routing/
              │   GET/POST/PATCH/PUT/DELETE,      │   Negotiation eines REST-Frameworks
              │   $batch (multipart+JSON), async  │   liefen leer (Servlet = ehrlicher)
              └──┬──────────┬───────────┬─────────┘
   RequestLimits─┤          │           ├─ EntityShaper ($select/$expand-Kopien,
   (Defence in   │          │           │   nested Options, $levels, $ref-Splice)
    depth)       │          │           └─ ODataJson (Rows/Fehler, Sanitizer)
        ┌────────▼───┐  ┌───▼───────────────────┐
        │ $metadata  │  │ eigener URI-/Query-    │  ANTLR4 (Olingo ist archiviert —
        │ E2: csdl   │  │ Parser (E4: query)     │  Eigenbau, OASIS-ABNF-Suiten als
        │ Ecore↔EDM  │  │ Resource-Path + Expr   │  Akzeptanzbasis: 710 Fälle)
        │ (OASIS-EDM-│  │ → typisiertes OCL-IR   │── CachingODataQueryParser (LRU
        │  Modell)   │  │ + $apply-Submodell     │   pro EClass, weak keys)
        └──────▲─────┘  └───────────┬────────────┘
               │                    │ OCL-IR (m2x ocl.model)
        ┌──────┴──────┐  ┌──────────▼─────────────────────────────┐
        │ E1: metadata│  │ SPIs (persistence.api): QueryService · │
        │ ODataAspect-│  │ WriteService · MediaService ·          │
        │ Provider +  │  │ DeltaService (+ ChangeJournal) ·       │
        │ vocabularies│  │ EntityRepository · ODataOperationHandler│
        └─────────────┘  └───┬──────────────────────────┬─────────┘
                     ┌───────▼────────┐        ┌────────▼────────┐
                     │ inmemory       │        │ command backend │
                     │ OclEvaluator = │        │ (Expression-IR, │
                     │ REFERENZ-      │◄─diff──│ JPA UND Mongo,  │
                     │ Semantik       │  Tests │ kein In-Memory) │
                     └────────────────┘        └─────────────────┘
   Antworten: E3 codec.json (OData-JSON) | XMI ($format=xml) | CSDL-XML/-JSON ($metadata)

   Client (E8): ODataClient + fluenter EntitySetRequest — liest fremde $metadata über den
   E2-Read-Pfad zu Ecore (Schema-Registry-SPI, ADR-0007), dekodiert durch DASSELBE
   Codec-Profil wie der Server serialisiert. JDK HttpClient (injizierbar), kein JAX-RS.
```

## Bundles (16)

| Bundle | Etappe | Inhalt |
|---|---|---|
| `odata.metadata` | E1 | `ODataMetadataHandler` (dünner Adapter, ADR-0003): hängt das aufgelöste CSDL-Profil als `"odata"`-`AspectEntry` an jede registrierte `EPackage`. Kein eigenes Ecore |
| `odata.vocabularies` | E1 | OASIS Core/Capabilities/Validation/Measures als EPackages (CSDL-Read-Bootstrap, abhängigkeits-geordnetes `loadAll()`) |
| `odata.csdl` | E2 | `OdataResolver` (EPackage+`@OData.*`→Profil), Ecore↔EDM-Converter, `$metadata` XML+JSON, `CsdlXmlLoad` (XXE-gehärteter EINZIGER Ladepfad) |
| `odata.codec.json` | E3 | OData-JSON-Codec-Profil (`@odata.type`/`@odata.id`, `Edm.*`-Werteformate, IEEE754, metadata-Level) |
| `odata.ocl.evaluator` | #14 | OData-neutraler `OclEvaluator` (IR-Referenz-Semantik über m2x-OCL-ASTs, Kleene-3VL) + `OclEvaluationException`; hängt NUR am OCL-Modell — kein ANTLR, kein OData; konsumierbar von der persistence-jpa-Differential-TCK und dem Ingest-Mapping (persistence-jpa#96 §6.1) |
| `odata.query` | E4 | ANTLR4-Grammatik → OCL-IR, Resource-Path-Parser, `$apply`-Submodell, `OclTypeResolver` (ADR-0004), LRU-Cache; `ODataQueryParseException` erbt von der neutralen `OclEvaluationException` |
| `odata.operation.api` | E4 | `ODataOperationHandler`-SPI (Functions/Actions) |
| `odata.persistence.api` | E5 | `QueryService`/`ApplyQuery`/`WriteService`/`MediaService`/`DeltaService`-SPIs, `ChangeJournal`, `EntityRepository` |
| `odata.persistence.inmemory` | E5 | Referenz-**Lese**-Backend: `InMemoryQueryService`, `ApplyExecutor`, `FileEntityRepository` (XMI-Dir, beim Activate in den Speicher geladen) |
| `odata.persistence.inmemory.write` | E5 | Referenz-**Schreib**-Backend: `MemoryWriteRepository` (Write+Media+Journal). Eigenes Bundle (#149) |
| `odata.persistence` | #13/#11 | Backend-neutrale Query+Write+Delta+$apply über die Fennec-Persistence-SPI (`CommandPersistenceService`: Reads via `OclToExpr`→`QueryableResource.query` mit Capability-Vorvalidierung, Writes via Insert/Update/DeleteCommand + ChangeSet-Templates, Change-Tracking via Service-Layer-`ChangeJournal` + `key IN`-Requery durch den Read-Path; Nichtübersetzbares → 501) — bedient JPA UND Mongo, Nachfolger des handgebauten `odata.persistence.jpa` (RETIRED 2026-08-05, Bundle entfernt) |
| `odata.wire.api` | #119/#121 | `WireProfile`-SPI (ADR-0010): OData-Dialekte als Konfiguration — Kontrollinformation, Key-Literale, Links, Root-Dokument; plus das Wire-Mapping-Ecore |
| `odata.protocol.api` | #162 | Die Protokoll-Fakten dieses Servers als API: `ODataVersions` (unterstützte Versionen, kanonische OASIS-Spec-IRIs, Conformance-Level). NUR Konstanten — kein EMF, kein Servlet, keine `uses`-Constraints, damit ein Konsument (DCAT-`dct:conformsTo`) sich nicht an die Runtime bindet (ADR-0012) |
| `odata.runtime` | E6/E7 | `ODataServlet` + `ODataRequestFilter`/`RequestLimits`/`EntityShaper`/`ODataJson` |
| `odata.schema.api` | E8 | Client-Schema-Registry-SPI (Reader/Registrar/Resolver, ADR-0007) |
| `odata.client` | E8 | `ODataClient`, `EntitySetRequest`, `$batch` beide Wire-Formen, CSRF, Delta, Media |
| `odata.metadata.tests`, `odata.itests` | — | OSGi-Integrationstests (Whiteboard-Kette / echtes HTTP e2e) |
| `odata.live.tests` | — | Live-Interop (`liveTest`): TripPin/Demo/Northwind + Mirror-Round-Trip (s. publizierte Findings-Seite) |
| `odata.example` | — | Demo-Modell + Daten + `example.bndrun` + E9-Akzeptanz (python-odata, OASIS-XSL) |

## Architektur-Entscheidungen (Kurzform)

Gehaltene ADRs in `decisions/`: **0002** CSDL über das OASIS-EDM/EDMX-EMF-Modell
(`org.odata.csdl.model`, 761 ExtendedMetaData-Annotationen = fertiges XSD-Mapping) ·
**0003** Konversionslogik vollständig im Converter, der Metadata-Handler nur
dünner Kompositions-Adapter · **0004** Type-Resolution standalone im Query-Bundle ·
**0006** JPA-Backend als Criteria-Eigenbau hier im Repo · **0007** Client-Schema-Registry
als SPI (Fetch/Convert ↔ Persistenz/Lookup entkoppelt) · **0008** `$expand`-Optionen:
Pushdown, wo das Backend die Capability deklariert; In-Memory auf geshapten Kopien als
benannte Rückfallebene · **0009** eine per `odata.model.entitysets` eingeschränkte Root
beschreibt in `$metadata` die Typ-Hülle ihrer Sets, keine Exclude-Liste ·
**0010** OData-Dialekte als `WireProfile`-Konfiguration pro Root, die Runtime bleibt
dialektfrei · **0011** die Form der Entity-Id (kanonische URL oder IRI-Key) ist eine
Eigenschaft der Root, das Percent-Encoding gehört in die Aufrufer · **0012** die
Protokoll-Fakten (Versionen, Spec-IRIs, Conformance-Level) als eigenes, constraint-freies
API-Bundle plus Service-Properties, statt Literale in der Runtime.

Als Fakt (frühere Gegen-ADRs 0001/0005 entfernt): Transport ist ein **planes Jakarta-Servlet
am OSGi HTTP Whiteboard** (kein Jakarta REST — bei einer selbst parsenden Catch-All-Ressource
laufen Routing/Negotiation eines REST-Frameworks leer); **kein Olingo zur Laufzeit** (Projekt
archiviert) — URI-Parser und Batch-Splitter sind Eigenbau auf der ANTLR4-Infrastruktur, die
normativen OASIS-ABNF-Testfälle (vendored) sind die Akzeptanzbasis; Olingo-Quellcode bleibt
Studien-Referenz (`reference/`-Regeln: studieren, nicht kopieren — Apache-2.0 vs. EPL-2.0).

Weitere Grundsätze: **OCL ist das interne Predicate-IR** für `$filter`/`$orderby` (m2x
`ocl.model`); **`$apply` ist ein eigenes Submodell** (`apply.ecore`), NICHT in OCL gepresst;
**Backend-Pushdown ist Pflicht** — Übersetzungslücken werfen `UnsupportedOperationException`
→ ehrliches 501, nie stilles In-Memory-Filtern oder falsche Antworten; der In-Memory-
`OclEvaluator` definiert die Referenz-Semantik, Differenzialtests halten die IR-Engines dagegen.

## Request-Lifecycle

**Lesen (GET):**
1. `ODataRequestFilter` erzwingt die `RequestLimits` VOR jeder Dispatch-Arbeit (Servlet
   prüft nochmal — Defence in depth).
2. CORS (optional, config-gated) · `OData-Version`-Negotiation (4.01, außer Client pinnt 4.0) ·
   Options-Normalisierung (4.01: case-insensitiv, `$`-präfixlos; Whitelist: bekannt-unsupported
   → 501, unbekannt `$x` → 400, Custom ignoriert) · Metadata-Level + IEEE754 request-scoped
   (ThreadLocals, save/restore wegen `$batch`-Sub-Requests).
3. Routing: `/` Service-Doc · `/$metadata` CSDL XML/JSON · `/$async/<id>` Status-Monitor ·
   `/$batch` · sonst eigener Resource-Path-Parser (`Set(key)`, Walks, Casts, Key-as-Segment,
   `$value`/`$count`/`$ref`, Operations, `$entity?$id=`; `$crossjoin`/`$all` → 501).
4. Parsen: `$filter`/`$orderby`/`$apply`/nested Options → typisiertes OCL-IR gegen die
   Kontext-EClass (unbekannte Namen → 400). **Keys werden als Literal-AST GEBAUT, nie
   geparst** (Injection bleibt ein Literalwert). `@`-Aliase rekursiv mit Tiefen-Cap.
5. `QueryService.execute/executeApply` — Backends sehen NUR das IR; `$expand`-Pfade gehen
   als Prefetch-Hint mit (`EntityQuery.expand` — Backends MÜSSEN expandierte Navigationen
   effizient materialisieren, kein N+1, keine Lazy-Proxies nach außen).
6. Antwort: `EntityShaper`-Kopien (select/expand/nested Options/$levels VOR dem Pruning) →
   E3-JSON oder XMI; Paging → `@odata.nextLink` (peek top+1); Delta → `@odata.deltaLink`.
   Fehler → sanitisiertes OData-Error-JSON (nie Stacktraces/Klassennamen; 500er werden
   serverseitig ERROR-geloggt).

**Schreiben:** POST/PATCH/PUT/DELETE auf Set/Entity/Property/`$ref`/Media; Payload-Dekodierung
über den E3-Codec (kein manuelles JSON-Parsen), `@odata.bind` wird vor dem Codec extrahiert;
ETags/If-Match (428/412); Deep Insert; PATCH-Collection-Update (`#$delta`) all-or-nothing;
Guards 415/413/400/405/409.

**`$batch`:** beide Wire-Formen (multipart + JSON), Change-Sets atomar über die
WriteService-Transaktion; Sub-Requests laufen re-entrant durch dasselbe Servlet
(`BatchHttpRequest`/`BatchHttpResponse`-Captures).

**Async (`Prefer: respond-async`, 11.6):** Ausführung auf einem Virtual-Thread-Worker
(`Future`-Semantik: Poll-Monitor `isDone()`, DELETE = `cancel(true)` unterbricht wirklich);
sofortige 202 + Monitor-URL; Monitor liefert 202 solange läuft, das Ergebnis GENAU EINMAL
als `application/http`, danach 404; bounded LRU (100), Eviction cancelt.

**Delta (`Prefer: odata.track-changes`, 11.3):** zustandsloser Server — der Delta-Link
re-encodiert die Defining-Query um einen opaken Journal-Token; `ChangeJournal` in beiden
Backends (TX-fest: Seq-Vergabe erst beim Commit); Removals in 4.0- UND 4.01-Form
(Versions-Negotiation); `$expand`-Deltas als Full-Representation; Delta-Paging via
`Prefer: maxpagesize`; Retention überschritten → ehrlich 410 + Refetch-URL.

## Security-Defaults

| Schutz | Default | Konfiguration |
|---|---|---|
| `$top`-Ceiling (greift auch ohne Client-`$top`) | 1000 | `odata.max.top` (PID `org.eclipse.fennec.odata.servlet`) |
| Max. Expression-Länge (alle Options inkl. nested + `@`-Aliase) | 4096 | `odata.max.expression.length` |
| Max. Klammer-Tiefe (Parser-Bomb-Guard, O(n)-Scan VOR dem Parsen, underflow-fest) | 64 | `odata.max.nesting.depth` |
| Pfadlänge Resource-Path / Segment-Zahl | 4096 / 16 | (fix) |
| Write-Body-Limit | 1 MiB | `odata.max.body.size` |
| JPA Server-Driven-Paging-Cap (ohne Client-`$top`) | 1000 | `odata.jpa.max.page.size` (PID `…persistence.jpa`) |
| Injection | strukturell: einziger Query-Pfad ist das typisierte IR, kein String-Concat in Backends; unbekannte Properties/Funktionen → 400; klammerfreie Tiefen-Rekursion via StackOverflow-Guard → 400 | — |
| XXE | `CsdlXmlLoad.secureOptions()` = der EINE CSDL/EDMX-Ladepfad (DOCTYPE + externe Entities aus) — gilt auch für fremdes `$metadata` im Client | — |
| Fehler-Leaks | 500 generisch, Meldungen JSON-escaped, control-chars raus, 500-Zeichen-Cap | — |
| Header-Injection | Entity-Keys in `Location`/`OData-EntityId` control-char-escaped | — |
| Pfad-/Objekt-Leaks | Serialisierung nur über Shaper-KOPIEN mit mitkopierten Expand-Zielen (interne Referenzen, keine Server-Originale) | — |
| Dateizugriff | `FileEntityRepository` liest NUR das konfigurierte Verzeichnis, einmalig bei Aktivierung | `directory` (Factory-PID `…repository.file`) |
| CORS | aus, bis Origin(s) konfiguriert | `odata.cors.origin` |
| Client-SSRF | fremder Origin in `@odata.nextLink` abgelehnt; Same-Host-http→https-Upgrade, nie Downgrade; Response-Read gedeckelt/gestreamt; BOM-Strip | — |
| Auth/TLS | out-of-scope — vorgelagerte Infrastruktur | — |

## Teststrategie

- **Unit + e2e**: Mockito-Servlet-Tests UND OSGi-itests über echtes HTTP (Jetty12); Security
  destruktiv getestet (Injection-Strings, Parser-Bomben, Exhaustion, Leak-Freiheit).
- **OASIS-ABNF-Harnesses** (3 Suiten, `@TestFactory` über vendorte offizielle Testfälle):
  710 Fälle, 697 verifiziert / 13 Skips — jeder Skip ist benanntes Backlog
  (im internen Aufgaben-Dokument geführt). Skip-Semantik: `OUT_OF_SCOPE` wird gar nicht generiert
  (dokumentierte Auslassung), `BACKLOG` = Assumption-Skip als Regressions-Radar.
- **Differenzial-Backend-Harness**: EIN Edge-Case-Datensatz in JPA (H2) und In-Memory, ein
  Query-Corpus über beide, Ergebnis-Parität asserted (fand den 3-wertige-Null-Logik-Bug).
- **Deterministische Performance**: SQL-Statement-COUNTS statt Wanduhr (fand ein echtes N+1);
  `perfTest` (50k Zeilen, konstante Statement-Zahl) als CI-Gate; JaCoCo-Floor an `check`.
- **Live-Interop** (`liveTest`, `@Tag("live")`, nicht in CI): Client gegen TripPin/Demo/
  Northwind + Mirror-Round-Trip (fremdes Schema auf UNSEREM Server, identische Request-Specs
  gegen beide). Jeder Live-Fund ist per Spec-Trace-Back als OFFLINE-Guard fixiert
  (publizierte Seite „Live Interop Findings").
- **Fremd-Tooling-Akzeptanz** (E9-light): python-odata (unabhängiger V4-Client) und die
  offizielle OASIS `V4-CSDL-to-JSONSchema.xsl` gegen unser `$metadata` + Live-Payloads.

## Erfahrungswissen (Gotchas, dauerhaft gültig)

**Build/Workspace:**
- bnd `-generate` und IDE-Builds löschen `generated/buildfiles` — der Marker, über den das
  Workspace-Repository Bundles sieht. Ist `jar` gleichzeitig up-to-date, bleibt das Bundle
  unsichtbar → wechselnde „cannot be resolved". Guard im Root-`build.gradle`: `jar` nur
  up-to-date solange der Marker existiert. Parallel offene Eclipse-IDE verschärft das.
- fennecEMF `-generate` BESITZT und LEERT `src-gen` — der ANTLR-Parser lebt deshalb im
  eigenen Source-Folder `src-gen-parser`.
- ANTLR-Regeneration: Rezept im `bnd.bnd` des Query-Bundles; braucht `-Xexact-output-dir`
  und die Tool-Jars antlr4 + ST4 + antlr-runtime-3.5.3 aus `~/.m2`. Die Grammatik ist als
  Resource in der Bundle-Jar (`grammar/ODataFilter.g4`) — Rettungsanker.
- itests laufen gegen die BUNDLE-JARS: nach Servlet-Änderungen `:runtime:jar` bauen, sonst
  testet man den alten Stand. itests-`build.gradle` braucht explizites, null-gefiltertes
  `dependsOn` auf die Projekt-Jars (clean-build-Ordnung).

**Identität/Keys:**
- Zusammengesetzte Identität wird EINMAL an der EClass deklariert (`idFeatures`-Detail der
  Annotation `http://eclipse.org/fennec/persistence/1.0`, Namen in Key-Reihenfolge) — nicht
  über mehrere `isID`-Attribute: Ecore erlaubt höchstens eines
  (`validateEClass_AtMostOneID`), upstream `CompositeIds` verweigert die Mehrfachform seit
  persistence-jpa#115. Bei vorhandener Annotation wird `isID` gar nicht mehr gelesen.
- Zwei Vokabulare über denselben Attributen: `idFeatures` (Persistence-Identität, an der
  EClass) und `isID`/`@OData.Key` (OData-Key, pro Attribut). `OdataResolver` ist die EINZIGE
  Stelle, die alle drei Formen kennt; OData-zugewandte Schichten nehmen den Key aus dem
  aufgelösten Profil (`ODataClassProfile.getKeyPropertyNames()`), Backends über
  `EntityKeys`/`CompositeIds` aus derselben Deklaration. Kein `isID`-Scan mehr im Stack —
  vorher waren es 15 uneinheitliche Ableitungen (#35).
- Ein KEY-Property ist NIE nullable ([OData-CSDL]: „Key properties MUST NOT be nullable"), auch
  wenn sein Ecore-`lowerBound` 0 ist: `OdataResolver.forceKeyPropertiesNonNullable` überschreibt
  die `lowerBound==0`-Regel nach dem Auflösen der Key-Namen (#143). Der Bound ist in solchen
  Modellen KEIN Fehler — wird der Key erst an der Write-Boundary gemünzt (DCAT: `rdf:about` beim
  POST), erzwänge `lowerBound="1"` eine EMF-Validierung, die genau die Bodies ablehnt, die der
  Service annimmt. Das Flag ist reine Metadaten-Information: `isNullable()` wird AUSSCHLIESSLICH
  in `csdl/src` gelesen (beide `$metadata`-Writer + der Rückweg), nie im Request-Pfad — Forcieren
  ändert also nichts daran, was der Service akzeptiert. Beide Repräsentationen sind damit erledigt:
  der XML-Writer nimmt `Nullable` von dort, der JSON-Writer lässt `$Nullable` weg (Default false).
  ACHTUNG Rückweg: `EdmToEcoreConverter.applyBounds` macht daraus wieder `lowerBound=1` — korrekt
  als OData-Kontrakt, aber ein Client-seitiges Ecore akzeptiert den keylosen POST-Body dann nicht.
- Ein Key darf `/` und `:` ENTHALTEN (IRI-Keys sind in RDF-abgeleiteten Modellen der Normalfall,
  nicht der Sonderfall). Referenz-Ziele (`@odata.id`, `@odata.bind`, `$id`) werden deshalb nie am
  letzten `/` gespalten: `ODataServlet.serviceRelative` schneidet die SERVICE-ROOT ab (konfigurierte
  Base-URL, sonst Schema+Authority plus Base-Pfad bzw. Context-Root), der Rest läuft durch denselben
  Resource-Parser inklusive `keyAsSegment` wie jeder andere Pfad (#152). Der Host wird bewusst nicht
  verglichen — Proxy, Schema-Wechsel und Zweitname adressieren dieselbe Root.
- Emittiert wird der Key percent-kodiert (`urlKeyValue` VOR dem Literal-Builder — Quotes, `=`
  und `,` sind Struktur und müssen roh bleiben; das einfache Anführungszeichen verdoppelt der
  Builder eine Schicht tiefer, wird also nicht kodiert; Zahlen/Daten/GUIDs gar nicht, sonst
  verlieren sie beim Zurücklesen ihren Token-Typ). Der Key, den ein BACKEND adressiert, wird
  NICHT kodiert — daher `rawKeyOf` (SPI) vs. `urlKeyOf` (URL) im `WriteDispatcher` (#153).
- Eine Entity hat EINE Entity-Id ([OData-Protocol] 4.1). Der Codec kann sie nicht schreiben (er
  kennt die Service-Root nicht und schrieb als `@odata.id` den rohen Key), deshalb setzt
  `ResponseFormatter.entityId` sie dort, wo jeder JSON-Knoten noch seine `EObject` kennt. Ihre
  FORM ist pro Root konfigurierbar (`odata.entity.id`, ADR-0011): kanonische URL oder IRI-Key;
  bei IRI-Keys trägt auch `minimal` die Id, weil 4.5.8 sie dann verlangt. Altes Verhalten
  (unkodierte `@odata.id`) bleibt eingangsseitig toleriert — das Percent-Dekodieren ist
  nachsichtig (einzelnes `%` bleibt stehen).
- `ODataServlet.profiles` cacht Profile pro EPackage (WeakHashMap, keine Invalidierung).
  Ein Modell, das seinen Key zur Laufzeit ändert, wird aus dem alten Profil beantwortet —
  in Tests deshalb pro Test frisches Package, nicht mitten im Test mutieren.

**EMF/Codec:**
- `EcoreUtil.Copier` default `useOriginalReferences=true` — nicht mitkopierte Ziele bleiben
  als ORIGINALE referenziert (Server-Objekt-Leak in die Serialisierung). `Copier(true, false)`:
  gedroppte Refs = Rekursions-Cutoff UND erzwungene Payload-Internität.
- Der generische Codec kann OData-KONTROLLINFORMATION nicht schreiben: er kennt weder die
  Service-Root (`@odata.id` wurde der rohe Key-Wert) noch den OData-Namespace (`@odata.type`
  wurde der nackte EClass-Name, dazu das Codec-eigene `_schema`-Member aus
  `TypeStrategy.SCHEMA_AND_TYPE`). `ResponseFormatter` setzt beides pro Knoten, wo jeder
  JSON-Knoten noch seine `EObject` kennt — damit auch für Collection-Member und expandierte
  Kinder (#153/#154). Die Codec-KONFIGURATION bleibt unangetastet, weil derselbe Resolver
  auch den LESEWEG baut: `TypeStrategy` dort umzustellen änderte, wie Payloads dekodiert
  werden. Gemessen: beide Schreibweisen werden eingangsseitig akzeptiert, inklusive
  `#Ns.Type` für abgeleitete Typen.
- Der Parser-Cache teilt AST-INSTANZEN (read-only-Kontrakt). Wer einen gecachten AST in ein
  EMF-Containment einbettet, REPARENTET ihn — vorher kopieren (biss beim JPA-Delta-Filter).
- `EcorePackage.Literals.EOBJECT.isSuperTypeOf(…)` greift bei DYNAMISCHEN EClasses nicht
  (impliziter Supertyp) — explizit behandeln.
- Codec: `useId(false)` setzt nur die idStrategy und darf nicht danach überschrieben werden
  (Builder-Reihenfolge); gegen `_id`-Leaks zusätzlich `idKeyMode("FEATURE_ONLY")`.
- XMI unter `$select` ist eine PROJEKTION: unset ≠ Default nicht unterscheidbar, Pflicht-
  Features fehlen ggf. — ladbar, aber nicht Diagnostician-valide (Key überlebt immer).

**Primitive Typen / XSD-Modelle (#144):**
- `EdmTypes` bildet NEBEN den `EcorePackage`-Primitiven auch die XSD-Datentypen aus
  `XMLTypePackage` ab — eine aus einem XSD generierte Ecore typisiert fast jedes Feature damit,
  und der frühere `Edm.String`-Default hat für numerische, temporale und binäre Daten einen
  String-Kontrakt veröffentlicht (`byteSize gt 1000` verglich lexikographisch: erfolgreich und
  falsch). Die XSD-Einträge sind VORWÄRTS-ONLY; der kanonische Rückweg (fremdes `$metadata`
  lesen) bleibt auf den Ecore-Primitiven.
- Kein Attribut bekommt einen Edm-Typ, dessen Wertebereich es überschreiten könnte: die
  BigInteger-Familien und `xs:unsignedLong` bleiben `Edm.Decimal` (als JSON-NUMBER serialisiert,
  also weiterhin numerisch vergleichbar). Typen ohne Edm-Gegenstück (`gYear`, `gMonth`, …)
  bleiben `Edm.String`, statt als etwas deklariert zu werden, das sie nicht serialisieren können.
- GOTCHA: die Wertklassen der XSD-Zeittypen sind `XMLGregorianCalendar` bzw.
  `javax.xml.datatype.Duration` — BEIDE implementieren `Comparable` NICHT. Ein deklarierter
  `Edm.Date`/`Edm.Duration` ohne Behandlung im `OclEvaluator` heißt: `$metadata` verspricht eine
  Ordnung, die der Service nicht auswerten kann (400 statt Ergebnis). Der Evaluator vergleicht
  diese Werte deshalb über den INSTANT bzw. die LÄNGE in Sekunden, nie über die Repräsentation;
  `ZonedDateTime.compareTo` taugt dafür nicht, weil es bei gleichem Moment auf Lokalzeit und
  Zonen-Id zurückfällt (10:15Z ≠ 12:15+02:00).
- `$orderby`-Sortierschlüssel kommen aus `OclEvaluator.orderingKey(…)` — dieselbe Semantik wie
  die Relationaloperatoren. Eigene `asComparable`-Kopien in Backends driften sonst von `$filter`
  ab (die In-Memory-Backends hatten zwei).
- Eine Duration in Jahren/Monaten hat KEINE feste Länge (P1M ist weder länger noch kürzer als
  P30D) und wird für `lt`/`gt`/`$orderby` abgelehnt statt geraten. GLEICHHEIT bleibt entscheidbar
  (`P1M eq P1M` wahr, `P1M eq P30D` schlicht falsch = XSD-INDETERMINATE) — `eq`/`ne` dürfen nicht
  verweigern, was nur die Ordnung muss. `Edm.Duration` ist day-time-only; solche Werte können nur
  aus `xs:duration`-Daten stammen.

**Servlet/Container:**
- Der Container RECYCELT Request/Response, sobald der annehmende Thread zurückkehrt —
  Hintergrund-Worker (async) arbeiten auf einem Snapshot (`BatchHttpRequest.asyncSnapshot`),
  ThreadLocals (`METADATA_LEVEL`/`IEEE754`) reisen explizit mit.
- `Location` ist eine relative URI-Referenz (RFC 7231) — `java.net.http.HttpRequest`
  braucht absolute URIs, Clients müssen gegen den Service-Host resolven.
- Mockito-Stubs für `getParameterNames()` liefern EINE erschöpfbare Enumeration —
  Servlet-Code iteriert deshalb über `getParameterMap()`.
- DEKODIER-GRENZE: Der Container dekodiert den PFAD (`getPathInfo`) und den Query-String
  (`getParameter`; im `$batch` macht das `BatchHttpRequest.parseQuery` selbst) — einen BODY
  dekodiert niemand. Eine Entity-URL aus einem Payload muss der Code deshalb selbst
  percent-dekodieren (`ODataServlet.percentDecode`, nachsichtig: einzelnes `%` bleibt stehen,
  `+` ist ein Plus und kein Space — das ist ein Pfad, kein Formularfeld), ein `$id` aus der Query
  NICHT, sonst zweifach (#152).

**JPA/EclipseLink:**
- `CriteriaBuilder.extract` existiert erst ab Persistence 3.2 — Datums-Funktionen laufen
  über die EclipseLink-Expression-Brücke (`JpaCriteriaBuilder.toExpression/fromExpression`).
- Eager Collection-Features laden PRO ZEILE (N+1) — Batch-IN-Hints für alle to-many,
  LEFT-Fetch-Joins für single-valued `$expand`-Ketten (per Präfix dedupliziert).
- Walks auf lazy Referenzen NACH EM-Close liefern unaufgelöste Proxies — Materialisierung
  (descend) muss bei offener Session passieren; `EntityQuery.expand` ist der Vertrag dafür.
- **Subquery als Vergleichsoperand**: `CriteriaBuilder.greaterThanOrEqualTo`/`lessThan` (die
  `Comparable`-Overloads) casten ihre Operanden auf `ExpressionImpl` — eine `SubQueryImpl` ist
  keine und fliegt mit `ClassCastException`. Die NUMERISCHEN `ge/gt/lt/le`-Overloads casten auf
  `InternalSelection`, das die Subquery implementiert. Darum geht der gefilterte `$count`
  (korrelierte COUNT-Subquery, Long) über `cb.ge/gt/lt/le`, nicht über `greaterThanOrEqualTo`.
- **`treat()` in einem OR**: EclipseLinks `cb.treat(root, Sub).get(attr)` liefert für
  Nicht-`Sub`-Zeilen `null` (3VL-Ausschluss dieses Disjunkts), statt die ganze Query auf den
  Subtyp einzuschränken — eine Nicht-Subtyp-Zeile, die den anderen OR-Zweig erfüllt, überlebt
  also korrekt. Per OR-Probe im Cast-Test abgesichert (sonst wäre der Cast-Pushdown unsicher).
- Lokale `emf.persistence-jpa`-Fixes (Metamodel-Sichtbarkeit dynamischer Typen,
  `EBigDecimal`-Scale) liegen auf Feature-Branch — im internen Aufgaben-Dokument geführt.

**Speicher:**
- `ODataJsonResourceImpl.RESOLVED` ist eine WeakHashMap (Profile referenzieren das EPackage
  nicht zurück). Beim `CachingODataQueryParser` reichen weak keys NICHT
  (AST→referredProperty→EClass = value→key) — LRU-Kapazität begrenzt, echtes Freigeben via
  `invalidate(EClass)` (Anbindung ans Provider-Lifecycle: offen, Tasks §6).
