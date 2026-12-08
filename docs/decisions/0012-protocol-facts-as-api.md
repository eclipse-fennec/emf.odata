# ADR 0012 – Die Protokoll-Fakten des Servers als eigenes API-Bundle

| Feld     | Wert                                                                          |
|----------|-------------------------------------------------------------------------------|
| Status   | Akzeptiert                                                                    |
| Datum    | 2026-12-08 (Abschnitt 4 nachgetragen am 2026-12-08, #164)                     |
| Betrifft | emf.odata#162, #164 (data.atlas#47); neues Bundle `odata.protocol.api`, `ODataServlet`, `DeltaDispatcher` |

## Kontext

Die DCAT-Publikation des Data Atlas beschreibt jeden veröffentlichten Endpoint als
`dcat:DataService`, und ein Katalogeintrag für einen Protokoll-Endpoint trägt
`dct:conformsTo` mit der Spezifikation, die der Dienst implementiert (DCAT-AP). Welche
Versionen das sind, ist eine Eigenschaft **dieses Servers**, nicht der Atlas-Konfiguration.

Der `ODataServlet` wusste es und sagte es zweimal — beide Male als String-Literal:

* die Aushandlung von `OData-MaxVersion`/`OData-Version` ([OData-Protocol] 8.1.5/8.2.6)
  akzeptierte `"4.0"`/`"4.01"` und antwortete `"4.01"`;
* `$metadata` schrieb `Org.OData.Core.V1.ODataVersions = "4.0 4.01"` und
  `ConformanceLevel = Advanced` in die Container-Annotationen.

Für einen In-Process-Konsumenten gab es keinen Weg daran — außer `$metadata` über HTTP zu
holen und zu parsen, was ein Publikations-Handler nicht leisten kann und für genau ein
Metadaten-Feld eine absurde Abhängigkeit wäre. Die Folge: jeder Konsument kodiert die
Versionen hart und wird still falsch, sobald der Server eine neue implementiert.

## Entscheidung

### 1. Ein eigenes Bundle, nicht die Runtime und nicht `wire.api`

`org.eclipse.fennec.odata.runtime` ist zwar exportiert, aber sein `uses`-Constraint zieht
`jakarta.servlet`, EMF und das OCL-Modell mit. Ein Katalog-Publisher, der nur eine Zeichenkette
nennen will, hinge damit an der Auflösbarkeit der halben Runtime. `wire.api` wiederum ist die
Dialekt-SPI (ADR-0010) — die Protokollversionen sind kein Dialekt-Thema.

Deshalb ein neues, bewusst winziges Bundle `org.eclipse.fennec.odata.protocol.api`:
Konstanten, sonst nichts. Sein Manifest ist

```
Export-Package: org.eclipse.fennec.odata.protocol.api;version="1.0.0"
Import-Package: java.lang,java.util
```

— keine `uses`-Klausel, also keine Constraint-Vererbung an den Konsumenten. Das ist der
ganze Punkt des Bundles; eine spätere Erweiterung, die EMF oder Servlet hereinholen würde,
gehört woanders hin.

### 2. `ODataVersions` ist die einzige Quelle, auch für den Server selbst

Eine API, die neben der Implementierung steht, driftet. `ODataServlet` und `DeltaDispatcher`
lesen ihre Versionen deshalb aus denselben Konstanten, die der Konsument sieht:
die Aushandlung (`negotiateVersion`, die `OData-MaxVersion`-Prüfung, die 4.0-Sonderwege im
Delta-Pfad) und die beiden Container-Annotationen in `$metadata`.

| Konstante | Bedeutung |
|---|---|
| `SUPPORTED` | alle implementierten Versionen, älteste zuerst |
| `MAXIMUM` | die höchste — die `OData-Version` einer Antwort ohne niedrigeren Client-Pin |
| `SPECIFICATIONS` / `specification(v)` | die kanonischen OASIS-Spec-IRIs, in derselben Reihenfolge |
| `VERSIONS_ANNOTATION` / `VERSIONS_TERM` | der `Core.ODataVersions`-Eintrag in `$metadata` |
| `CONFORMANCE_LEVEL` (+ `_TERM`, `_ENUM_MEMBER`) | `Advanced`, geklauselt nachgewiesen in `odata-conformance-status.md` |

Die Spec-IRIs sind die OASIS-**latest-version**-URIs
(`…/odata/v4.01/odata-v4.01-part1-protocol.html`), nicht die eines Errata-Stands: ein
Katalogeintrag soll über Errata hinweg gültig bleiben.

### 3. Dieselben Fakten zusätzlich als Service-Properties

Wer die Fakten **pro Root** braucht, soll dafür keine Package-Abhängigkeit brauchen. Die
Servlet-Komponente registriert sie darum auch an der Service-Registry:

| Property | Wert |
|---|---|
| `odata.versions` | `String[] { "4.0", "4.01" }` |
| `odata.conforms.to` | `String[]` der Spec-IRIs, fertig für `dct:conformsTo` |
| `odata.conformance.level` | `Advanced` |

Ein wiederholter Name in `@Component(property = …)` ergibt ein Array
([OSGi Cmpn] 112.4.6); die Werte sind Compile-Zeit-Konstanten von `ODataVersions`, können
also nicht gegen die ausgehandelte `OData-Version` oder gegen `$metadata` driften. Ein
Konsument findet die Root über die Whiteboard-Properties derselben Registrierung
(`osgi.http.whiteboard.servlet.pattern`).

**Grenze:** Komponenten-Properties stehen in der Property-Präzedenz UNTER Configuration
Admin ([OSGi Cmpn] 112.6). Eine Konfiguration der Servlet-PID überschreibt sie also — und
ändert nichts an dem, was der Server aushandelt oder in `$metadata` schreibt. Die Root
erzählt dann genau dem Konsumenten etwas Falsches, für den diese Properties existieren.

### 4. Erkennen, nicht verhindern (#164)

Verhindern geht nicht: die Präzedenz ist Spezifikation, und sie ist richtig so. Also prüft
`ODataServlet` beim Activate die drei Properties gegen die Konstanten und **warnt** mit
Key, konfiguriertem und implementiertem Wert. Ein zweiter Hook ist nicht nötig: die
Komponente deklariert kein `modified`, eine Konfigurationsänderung deaktiviert und
reaktiviert sie also ([OSGi Cmpn] 112.7.1.3), und Activate läuft erneut.

Die Prüfung selbst liegt in `ODataVersions.overrides(Map)` und nicht im Servlet — dieselbe
Property-Form wird in `emf.ogc.features` wiederverwendet, und der zurückgegebene
`FactOverride` bringt seinen Text in `describe()` mit, damit beide Server dasselbe sagen.
Eine andere Schreibweise desselben Fakts (`"4.0 4.01"`, `"4.0,4.01"`, `String[]`,
`Collection`) ist keine Abweichung; ein FEHLENDES Property ist auch keine — es heißt, die
Root hat nie etwas veröffentlicht, und das sieht der Konsument als fehlendes Property statt
als falsches.

Der Weg dorthin ist Alltag, nicht Böswilligkeit: in data.atlas reichte der Endpoint-
Konfigurator alle `odata.*`-Keys seiner eigenen PID in die Servlet-Factory-Konfiguration
durch (Limits und CORS gehören dort hin). `odata.conforms.to` auf der Publikations-PID ist
der vorgesehene Weg, im Katalog etwas anderes zu sagen — derselbe String auf der
Servlet-PID lässt den Server sich selbst falsch melden. Eine PID Unterschied.

## Konsequenzen

* Ein Konsument (data.atlas) löscht seinen Workaround: dort waren die zwei Spec-URLs
  vorbelegt und per `odata.conforms.to` auf der Publikations-PID überschreibbar.
* Eine neue implementierte Version wird an **einer** Stelle eingetragen und erscheint damit
  in der Aushandlung, in `$metadata`, an der Service-Registry und bei jedem Konsumenten.
  Der Unit-Test des Bundles hält die Konstanten gegeneinander konsistent (jede Version hat
  genau ein IRI, die Annotation IST die Liste, `MAXIMUM` ist die höchste); der Integrationstest
  hält die Registry gegen die Leitung.
* Der Integrationstest deckt jetzt BEIDE Fälle ab: die unkonfigurierte Root, in der
  Registry und Leitung übereinstimmen, und die konfigurierte, in der sie das nachweislich
  nicht tun — vorher prüfte er die Invariante nur dort, wo sie ohnehin gilt.
* 16 Produktions-Bundles statt 15. Der Preis für ein Bundle dieser Größe ist ein Eintrag in
  jedem `.bndrun` — dafür bleibt die Abhängigkeitsrichtung sauber: `runtime` → `protocol.api`,
  und sonst niemand.
* `ODataClientConfig.odataMaxVersion()` bleibt bei seinem eigenen `"4.01"`-Default: was ein
  Client *anfragt*, ist Konfiguration, keine Aussage dieses Servers.
