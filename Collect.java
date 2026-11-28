import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PushbackInputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

/**
 * VisaraCast EPG archive collector.
 *
 * A provider's XMLTV feed reaches only about a day into the past, while the stream archive
 * (catch-up) goes back a week or more — and the app can only list a past programme it has guide
 * data for. A device that was switched off for a week therefore has a hole in its archive that
 * nothing can fill afterwards. This program is run every few hours (GitHub Actions) and keeps
 * what the feed said about each PAST day, so the app can load the days it missed.
 *
 * It reads the feed (EPG_URL), takes every programme that has started and is at most KEEP_DAYS
 * old, and merges it into one file per UTC day of its start:  DATA_DIR/YYYY-MM-DD.xml.gz
 * (plain XMLTV, times in UTC). Files older than KEEP_DAYS are removed. index.json lists the days.
 *
 * Single file, JDK only:   java Collect.java
 *
 * Environment:  EPG_URL (required; never printed) · DATA_DIR (default "data") · KEEP_DAYS (14)
 * Writes besides the day files:  changed.txt (files to upload), stale.txt (files to delete).
 */
public class Collect {

    record Prog(String channel, long start, long stop, String title, String desc) {}

    static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    static final long DAY = 86_400L;

    public static void main(String[] args) throws Exception {
        String url = System.getenv("EPG_URL");
        if (url == null || url.isBlank()) fail("EPG_URL is not set (add it as an Actions secret).");
        Path dir = Path.of(env("DATA_DIR", "data"));
        int keepDays = Integer.parseInt(env("KEEP_DAYS", "14"));
        long now = env("NOW", "").isBlank() ? Instant.now().getEpochSecond() : Long.parseLong(env("NOW", ""));
        long oldest = startOfDay(now) - (keepDays - 1) * DAY;
        Files.createDirectories(dir);

        // 1) The feed: everything that has started, bucketed by the UTC day of its start.
        Map<LocalDate, Map<String, Prog>> fresh = new TreeMap<>();
        Map<String, long[]> span = new HashMap<>();          // channel -> [first start, last stop] in the feed
        long[] counts = new long[2];                          // [programmes seen, kept]
        try (InputStream in = open(url)) {
            parse(in, p -> {
                counts[0]++;
                long[] s = span.computeIfAbsent(p.channel(), k -> new long[]{Long.MAX_VALUE, Long.MIN_VALUE});
                s[0] = Math.min(s[0], p.start());
                s[1] = Math.max(s[1], p.stop());
                if (p.start() > now || p.start() < oldest) return;
                counts[1]++;
                fresh.computeIfAbsent(day(p.start()), d -> new HashMap<>()).put(key(p), p);
            });
        }
        // A broken or empty feed must never overwrite good archive days.
        if (counts[0] < 100) fail("The feed has only " + counts[0] + " programmes — not publishing anything.");
        System.out.println("feed: " + counts[0] + " programmes, " + counts[1] + " already started and within " + keepDays + " days");

        // 2) Merge each touched day with what is already archived for it.
        List<String> changed = new ArrayList<>();
        Map<String, long[]> index = readIndex(dir.resolve("index.json"));   // day -> [programmes, updated]
        for (var e : fresh.entrySet()) {
            Path file = dir.resolve(e.getKey() + ".xml.gz");
            Map<String, Prog> merged = new HashMap<>();
            if (Files.exists(file)) {
                try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                    parse(in, p -> {
                        // What the feed covers for this channel but no longer lists was moved or
                        // cancelled: the feed is the newer truth for its own span.
                        long[] s = span.get(p.channel());
                        boolean superseded = s != null && p.start() >= s[0] && p.start() < s[1] && !e.getValue().containsKey(key(p));
                        if (!superseded) merged.put(key(p), p);
                    });
                }
            }
            int before = merged.size();
            boolean differs = false;
            for (var n : e.getValue().entrySet()) {
                Prog old = merged.put(n.getKey(), n.getValue());
                if (!n.getValue().equals(old)) differs = true;
            }
            long[] known = index.get(e.getKey().toString());
            if (!differs && Files.exists(file) && known != null && known[0] == merged.size()) continue;   // nothing new for this day
            write(file, merged);
            index.put(e.getKey().toString(), new long[]{merged.size(), now});
            changed.add(file.getFileName().toString());
            System.out.println(e.getKey() + ": " + merged.size() + " programmes (" + (merged.size() - before) + " new)");
        }

        // 3) Days that fell out of the window.
        List<String> stale = new ArrayList<>();
        try (var files = Files.list(dir)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                String name = f.getFileName().toString();
                Matcher m = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.xml\\.gz").matcher(name);
                if (!m.matches()) continue;
                if (LocalDate.parse(m.group(1)).atStartOfDay().toEpochSecond(ZoneOffset.UTC) < oldest) {
                    Files.delete(f);
                    index.remove(m.group(1));
                    stale.add(name);
                } else if (!index.containsKey(m.group(1))) {
                    index.put(m.group(1), new long[]{count(f), now});   // a file the index lost track of
                }
            }
        }
        index.keySet().removeIf(d -> !Files.exists(dir.resolve(d + ".xml.gz")));

        writeIndex(dir.resolve("index.json"), index, now);
        if (!changed.isEmpty() || !stale.isEmpty()) changed.add("index.json");
        Files.write(dir.resolve("changed.txt"), changed, StandardCharsets.UTF_8);
        Files.write(dir.resolve("stale.txt"), stale, StandardCharsets.UTF_8);
        System.out.println("days in archive: " + index.size() + ", changed files: " + changed.size() + ", removed: " + stale.size());
    }

    // --- XMLTV in ---------------------------------------------------------------------------

    interface Sink { void accept(Prog p); }

    /** Streams an XMLTV document; only <programme> start/stop/channel, first title and first desc are read. */
    static void parse(InputStream in, Sink sink) throws Exception {
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);                      // no DTDs,
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);  // no external entities
        f.setProperty(XMLInputFactory.IS_COALESCING, true);
        XMLStreamReader r = f.createXMLStreamReader(in);
        String channel = null, title = null, desc = null;
        long start = 0, stop = 0;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "programme" -> {
                        channel = r.getAttributeValue(null, "channel");
                        start = time(r.getAttributeValue(null, "start"));
                        stop = time(r.getAttributeValue(null, "stop"));
                        title = null;
                        desc = null;
                    }
                    case "title" -> { if (channel != null && title == null) title = r.getElementText().trim(); }
                    case "desc" -> { if (channel != null && desc == null) desc = r.getElementText().trim(); }
                    default -> {}
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && r.getLocalName().equals("programme")) {
                if (channel != null && !channel.isBlank() && start > 0 && stop > start)
                    sink.accept(new Prog(channel, start, stop, title == null ? "" : title, desc == null || desc.isEmpty() ? null : desc));
                channel = null;
            }
        }
        r.close();
    }

    /** "20261128201500 +0100" (the offset is optional: then UTC) -> epoch seconds; 0 if unreadable. */
    static long time(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.length() < 14) return 0;
        try {
            LocalDateTime t = LocalDateTime.parse(s.substring(0, 14), STAMP);
            String off = s.substring(14).trim();
            ZoneOffset zone = off.isEmpty() ? ZoneOffset.UTC
                : ZoneOffset.of(off.length() == 5 ? off.substring(0, 3) + ":" + off.substring(3) : off);
            return t.toEpochSecond(zone);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** The feed over HTTP(S); gzip is detected from the content, not from the address. */
    static InputStream open(String url) throws IOException {
        java.net.URLConnection raw = URI.create(url).toURL().openConnection();
        if (!(raw instanceof HttpURLConnection c)) return sniff(raw.getInputStream());   // file: — local test runs
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(30_000);
        c.setReadTimeout(120_000);
        c.setRequestProperty("User-Agent", "visaracast-epg-archive");
        int code = c.getResponseCode();
        if (code / 100 != 2) fail("The feed answered HTTP " + code + ".");
        return sniff(c.getInputStream());
    }

    static InputStream sniff(InputStream source) throws IOException {
        PushbackInputStream in = new PushbackInputStream(new BufferedInputStream(source, 1 << 16), 2);
        int a = in.read(), b = in.read();
        if (b >= 0) in.unread(b);
        if (a >= 0) in.unread(a);
        return (a == 0x1f && b == 0x8b) ? new GZIPInputStream(in, 1 << 16) : in;
    }

    // --- archive out --------------------------------------------------------------------------

    static void write(Path file, Map<String, Prog> programmes) throws IOException {
        List<Prog> sorted = new ArrayList<>(programmes.values());
        sorted.sort((x, y) -> x.channel().equals(y.channel()) ? Long.compare(x.start(), y.start()) : x.channel().compareTo(y.channel()));
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(tmp)), StandardCharsets.UTF_8))) {
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv generator-info-name=\"visaracast-epg-archive\">\n");
            for (Prog p : sorted) {
                w.write("<programme start=\"" + stamp(p.start()) + "\" stop=\"" + stamp(p.stop()) + "\" channel=\"" + esc(p.channel()) + "\">");
                w.write("<title>" + esc(p.title()) + "</title>");
                if (p.desc() != null) w.write("<desc>" + esc(p.desc()) + "</desc>");
                w.write("</programme>\n");
            }
            w.write("</tv>\n");
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    static String stamp(long epoch) {
        return LocalDateTime.ofEpochSecond(epoch, 0, ZoneOffset.UTC).format(STAMP) + " +0000";
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                default -> { if (c >= 0x20 || c == '\n' || c == '\t') b.append(c); }   // no control characters in XML 1.0
            }
        }
        return b.toString();
    }

    static long count(Path file) throws Exception {
        long[] n = new long[1];
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            parse(in, p -> n[0]++);
        }
        return n[0];
    }

    // --- index.json -----------------------------------------------------------------------------

    static final Pattern INDEX_DAY = Pattern.compile("\"(\\d{4}-\\d{2}-\\d{2})\"\\s*:\\s*\\{\\s*\"programmes\"\\s*:\\s*(\\d+)\\s*,\\s*\"updated\"\\s*:\\s*(\\d+)\\s*\\}");

    static Map<String, long[]> readIndex(Path file) throws IOException {
        Map<String, long[]> days = new TreeMap<>();
        if (!Files.exists(file)) return days;
        Matcher m = INDEX_DAY.matcher(Files.readString(file));
        while (m.find()) days.put(m.group(1), new long[]{Long.parseLong(m.group(2)), Long.parseLong(m.group(3))});
        return days;
    }

    static void writeIndex(Path file, Map<String, long[]> days, long now) throws IOException {
        StringBuilder b = new StringBuilder("{\"visaracastEpgArchive\":1,\"generated\":" + now + ",\"days\":{");
        boolean first = true;
        for (var e : new TreeMap<>(days).entrySet()) {
            if (!first) b.append(',');
            first = false;
            b.append("\n  \"").append(e.getKey()).append("\":{\"programmes\":").append(e.getValue()[0])
                .append(",\"updated\":").append(e.getValue()[1]).append('}');
        }
        b.append("\n}}\n");
        Files.writeString(file, b.toString());
    }

    // --- helpers --------------------------------------------------------------------------------

    static String key(Prog p) { return p.channel() + "\u0001" + p.start(); }
    static LocalDate day(long epoch) { return LocalDate.ofEpochDay(Math.floorDiv(epoch, DAY)); }
    static long startOfDay(long epoch) { return Math.floorDiv(epoch, DAY) * DAY; }
    static String env(String name, String fallback) { String v = System.getenv(name); return v == null || v.isBlank() ? fallback : v; }

    static void fail(String message) {
        System.err.println("ERROR: " + message);
        System.exit(1);
    }
}
