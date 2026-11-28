# VisaraCast EPG-Archiv

Hält die Programmdaten (EPG) der **letzten 14 Tage** vor, damit VisaraCast das Archiv eines
Senders auch für Tage anzeigen kann, an denen das Gerät ausgeschaltet war.

Der Feed eines Anbieters reicht nur etwa einen Tag zurück, das Stream-Archiv aber eine Woche und
mehr. Eine vergangene Sendung lässt sich nur auswählen, wenn es Programmdaten für sie gibt. Wer
den Fernseher eine Woche nicht einschaltet, hat danach eine Lücke, die sich beim Anbieter nicht
mehr füllen lässt. Dieses Repository sammelt in der Zwischenzeit mit.

## Wie es arbeitet

- Eine GitHub-Action läuft alle vier Stunden (`.github/workflows/collect.yml`).
- `Collect.java` lädt den Feed, nimmt alle bereits begonnenen Sendungen und legt sie nach dem
  UTC-Tag ihres Beginns ab: `JJJJ-MM-TT.xml.gz` (XMLTV, Zeiten in UTC), dazu `index.json`.
- Die Dateien liegen als Anhänge des Releases **`archive`**. Tage, die älter als 14 Tage sind,
  werden gelöscht – das Repository selbst wächst nicht.
- Ein leerer oder kaputter Feed veröffentlicht nichts; vorhandene Tage bleiben, wie sie sind.

## Einrichten

1. **Feed-Adresse als Secret:** *Settings → Secrets and variables → Actions → New repository
   secret*, Name `EPG_URL`, Wert = die XMLTV-Adresse des Anbieters (die `url-tvg` der Playlist).
   Die Adresse erscheint nirgends im Repository und in keinem Log.
2. **Ersten Lauf starten:** *Actions → EPG-Archiv → Run workflow*. Danach läuft es von selbst.
3. **In VisaraCast eintragen** (Web-Einstellungen → „EPG-Archiv“):

   ```
   https://github.com/<Konto>/<Repository>/releases/download/archive
   ```

## Hinweise

- Das Repository ist öffentlich: Wer die Adresse kennt, kann die Tagesdateien lesen.
- Geplante Actions laufen bei GitHub ohne Zeitgarantie. Ein verspäteter Lauf verliert nichts,
  solange der Feed einen Tag zurückreicht.
- GitHub schaltet geplante Workflows in öffentlichen Repositories nach 60 Tagen ohne Commit ab.
  Der Workflow macht deshalb einmal im Monat einen kleinen Commit (`.keepalive`).
- Quelle der Dateien: das VisaraCast-Projekt, `tools/epg-archive/`.
