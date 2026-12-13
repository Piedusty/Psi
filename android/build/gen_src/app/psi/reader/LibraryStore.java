package app.psi.reader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Thread-safe local persistence for:
 *  - data/config.json (engine preferences & tool paths)
 *  - data/library.json (continue watching/reading + bookmarks across anime/manga/manhwa)
 *  - data/ani-hsts (exact ani-cli tab-separated history format: ep \t al:<id> \t title)
 */
public final class LibraryStore {
    private final Path dataDir;
    private final Path configFile;
    private final Path libraryFile;
    private final Path aniHstsFile;

    public LibraryStore(Path projectRoot) throws IOException {
        this.dataDir = projectRoot.resolve("data");
        Files.createDirectories(dataDir);
        this.configFile = dataDir.resolve("config.json");
        this.libraryFile = dataDir.resolve("library.json");
        this.aniHstsFile = dataDir.resolve("ani-hsts");
        ensureDefaults();
    }

    private void ensureDefaults() throws IOException {
        if (!Files.exists(configFile)) {
            saveConfig(defaultConfig());
        }
        if (!Files.exists(libraryFile)) {
            Map<String, Object> lib = new LinkedHashMap<>();
            lib.put("continueItems", List.of());
            lib.put("bookmarks", List.of());
            lib.put("trackedItems", Map.of());
            HttpSupport.writeUtf8(libraryFile, Json.stringify(lib));
        }
        if (!Files.exists(aniHstsFile)) {
            HttpSupport.writeUtf8(aniHstsFile, "");
        }
    }

    public static Map<String, Object> defaultConfig() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engineMode", "auto");
        m.put("defaultQuality", "best");
        m.put("defaultAudio", "sub");
        m.put("readerMode", "auto");
        m.put("dataSaver", false);
        m.put("bashPath", "");
        m.put("aniCliPath", "");
        m.put("mpvPath", "");
        m.put("vlcPath", "");
        return m;
    }

    public synchronized Map<String, Object> loadConfig() {
        try {
            Map<String, Object> loaded = Json.asMap(Json.parse(HttpSupport.readUtf8(configFile)));
            Map<String, Object> merged = defaultConfig();
            merged.putAll(loaded);
            return merged;
        } catch (Exception e) {
            return defaultConfig();
        }
    }

    public synchronized Map<String, Object> saveConfig(Map<String, Object> incoming) throws IOException {
        Map<String, Object> merged = Files.exists(configFile) ? loadConfig() : defaultConfig();
        for (String k : defaultConfig().keySet()) {
            if (incoming.containsKey(k)) {
                merged.put(k, incoming.get(k));
            }
        }
        HttpSupport.writeUtf8(configFile, Json.stringify(merged));
        return merged;
    }

    public synchronized Map<String, Object> loadLibrary() {
        try {
            Map<String, Object> raw = Json.asMap(Json.parse(HttpSupport.readUtf8(libraryFile)));
            Map<String, Object> lib = new LinkedHashMap<>();
            List<Map<String, Object>> cont = new ArrayList<>();
            for (Object obj : Json.asList(raw.get("continueItems"))) {
                Map<String, Object> norm = normalizeEntry(Json.asMap(obj), false);
                if (!Json.str(norm, "key").isEmpty()) cont.add(norm);
            }
            List<Map<String, Object>> marks = new ArrayList<>();
            for (Object obj : Json.asList(raw.get("bookmarks"))) {
                Map<String, Object> norm = normalizeEntry(Json.asMap(obj), true);
                if (!Json.str(norm, "key").isEmpty()) marks.add(norm);
            }
            Map<String, Object> tracked = new LinkedHashMap<>();
            Map<String, Object> rawTracked = Json.asMap(raw.get("trackedItems"));
            for (Map.Entry<String, Object> e : rawTracked.entrySet()) {
                Map<String, Object> norm = normalizeEntry(Json.asMap(e.getValue()), true);
                String tk = !Json.str(norm, "key").isEmpty() ? Json.str(norm, "key") : e.getKey();
                if (!tk.isEmpty()) {
                    norm.put("key", tk);
                    tracked.put(tk, norm);
                }
            }
            lib.put("continueItems", cont);
            lib.put("bookmarks", marks);
            lib.put("trackedItems", tracked);
            lib.put("aniHstsCount", readAniHsts().size());
            return lib;
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("continueItems", List.of());
            fallback.put("bookmarks", List.of());
            fallback.put("trackedItems", Map.of());
            fallback.put("aniHstsCount", 0);
            return fallback;
        }
    }

    public synchronized Map<String, Object> recordProgress(Map<String, Object> entry) throws IOException {
        Map<String, Object> lib = loadLibrary();
        List<Map<String, Object>> items = new ArrayList<>();
        String key = Json.str(entry, "key");
        if (key.isEmpty()) throw new IllegalArgumentException("Missing entry key");

        Map<String, Object> prev = null;
        for (Object obj : Json.asList(lib.get("continueItems"))) {
            Map<String, Object> existing = Json.asMap(obj);
            if (key.equals(Json.str(existing, "key"))) {
                prev = existing;
                break;
            }
        }

        Map<String, Object> merged = new LinkedHashMap<>();
        if (prev != null) {
            merged.putAll(prev);
        }
        for (Map.Entry<String, Object> e : entry.entrySet()) {
            if (e.getValue() != null) {
                merged.put(e.getKey(), e.getValue());
            }
        }
        merged.put("updatedAt", System.currentTimeMillis());
        Map<String, Object> normalized = normalizeEntry(merged, false);
        items.add(normalized);

        for (Object obj : Json.asList(lib.get("continueItems"))) {
            Map<String, Object> existing = Json.asMap(obj);
            if (!key.equals(Json.str(existing, "key"))) {
                items.add(existing);
            }
            if (items.size() >= 60) break;
        }

        lib.put("continueItems", items);
        syncTrackedFromProgressLocked(lib, normalized);
        persistLibrary(lib);

        // Mirror anime entries to standard ani-cli ani-hsts file
        if ("anime".equalsIgnoreCase(Json.str(normalized, "mediaType"))) {
            String alId = Json.str(normalized, "anilistId");
            String ep = !Json.str(normalized, "episode").isEmpty()
                ? Json.str(normalized, "episode")
                : Json.str(normalized, "progressValue");
            String title = Json.str(normalized, "title");
            if (!alId.isEmpty() && !ep.isEmpty() && !title.isEmpty()) {
                updateAniHsts(ep, alId, title);
            }
        }
        return loadLibrary();
    }

    public synchronized Map<String, Object> toggleBookmark(Map<String, Object> entry) throws IOException {
        Map<String, Object> lib = loadLibrary();
        String key = Json.str(entry, "key");
        if (key.isEmpty()) throw new IllegalArgumentException("Missing bookmark key");

        List<Map<String, Object>> bookmarks = new ArrayList<>();
        boolean existed = false;
        for (Object obj : Json.asList(lib.get("bookmarks"))) {
            Map<String, Object> existing = Json.asMap(obj);
            if (key.equals(Json.str(existing, "key"))) {
                existed = true;
            } else {
                bookmarks.add(existing);
            }
        }
        if (!existed) {
            Map<String, Object> added = normalizeEntry(new LinkedHashMap<>(entry), true);
            added.put("savedAt", System.currentTimeMillis());
            bookmarks.add(0, added);
        }
        lib.put("bookmarks", bookmarks);
        persistLibrary(lib);
        return Map.of("bookmarked", !existed, "library", loadLibrary());
    }

    public synchronized Map<String, Object> exportBackup() {
        Map<String, Object> lib = loadLibrary();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("app", "Psi");
        out.put("version", 2);
        out.put("exportedAt", System.currentTimeMillis());
        out.put("config", loadConfig());
        out.put("continueItems", lib.getOrDefault("continueItems", List.of()));
        out.put("bookmarks", lib.getOrDefault("bookmarks", List.of()));
        out.put("trackedItems", lib.getOrDefault("trackedItems", Map.of()));
        return out;
    }

    public synchronized Map<String, Object> upsertTracked(Map<String, Object> entry) throws IOException {
        String key = Json.str(entry, "key");
        if (key.isEmpty()) throw new IllegalArgumentException("Missing tracked key");
        Map<String, Object> lib = loadLibrary();
        Map<String, Object> tracked = new LinkedHashMap<>(Json.asMap(lib.get("trackedItems")));
        String reqStatus = Json.str(entry, "status").trim().toLowerCase(Locale.ROOT);
        if ("none".equals(reqStatus) || "remove".equals(reqStatus)) {
            tracked.remove(key);
        } else {
            Map<String, Object> existing = Json.asMap(tracked.get(key));
            Map<String, Object> next = new LinkedHashMap<>(existing);
            for (Map.Entry<String, Object> e : entry.entrySet()) {
                if (e.getValue() != null) next.put(e.getKey(), e.getValue());
            }
            next.put("key", key);
            int existingTotal = Json.numInt(existing.get("totalCount"), 0);
            int incomingTotal = Json.numInt(entry.get("totalCount"), 0);
            int effectiveTotal = incomingTotal > 0 ? incomingTotal : existingTotal;
            if (effectiveTotal > 0) next.put("totalCount", effectiveTotal);
            next.put("progress", clampTrackedProgress(Json.numInt(next.get("progress"), 0), effectiveTotal));
            if (Json.str(next, "status").isEmpty()) {
                String mt = Json.str(next, "mediaType");
                next.put("status", "anime".equalsIgnoreCase(mt) ? "watching" : "reading");
            }
            next.put("updatedAt", System.currentTimeMillis());
            tracked.put(key, normalizeEntry(next, true));
        }
        lib.put("trackedItems", tracked);
        persistLibrary(lib);
        return loadLibrary();
    }

    public synchronized int mergeTrackedList(List<Map<String, Object>> incoming) throws IOException {
        if (incoming == null || incoming.isEmpty()) return 0;
        Map<String, Object> lib = loadLibrary();
        Map<String, Object> tracked = new LinkedHashMap<>(Json.asMap(lib.get("trackedItems")));
        int count = 0;
        for (Map<String, Object> row : incoming) {
            String key = findTrackedMatchKey(tracked, row);
            if (key.isEmpty()) key = Json.str(row, "key");
            if (key.isEmpty()) continue;
            Map<String, Object> cur = Json.asMap(tracked.get(key));
            Map<String, Object> merged = new LinkedHashMap<>(cur);
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getValue() != null && !String.valueOf(e.getValue()).isEmpty()) {
                    merged.put(e.getKey(), e.getValue());
                }
            }
            merged.put("key", key);
            int curTotal = Json.numInt(cur.get("totalCount"), 0);
            int incTotal = Json.numInt(row.get("totalCount"), 0);
            int effTotal = incTotal > 0 ? incTotal : curTotal;
            if (effTotal > 0) merged.put("totalCount", effTotal);
            int curP = Json.numInt(cur.get("progress"), 0);
            int incP = Json.numInt(row.get("progress"), 0);
            merged.put("progress", clampTrackedProgress(Math.max(curP, incP), effTotal));
            tracked.put(key, normalizeEntry(merged, true));
            count++;
        }
        lib.put("trackedItems", tracked);
        persistLibrary(lib);
        return count;
    }

    private static String findTrackedMatchKey(Map<String, Object> tracked, Map<String, Object> row) {
        String key = Json.str(row, "key");
        if (!key.isEmpty() && tracked.containsKey(key)) return key;
        int alId = Json.numInt(row.get("anilistId"), 0);
        int malId = Json.numInt(row.get("malId"), 0);
        String mt = Json.str(row, "mediaType");
        for (Map.Entry<String, Object> e : tracked.entrySet()) {
            Map<String, Object> existing = Json.asMap(e.getValue());
            String exMt = Json.str(existing, "mediaType");
            boolean sameSide = "anime".equalsIgnoreCase(mt) == "anime".equalsIgnoreCase(exMt);
            if (!sameSide) continue;
            if (alId > 0 && Json.numInt(existing.get("anilistId"), 0) == alId) return e.getKey();
            if (malId > 0 && Json.numInt(existing.get("malId"), 0) == malId) return e.getKey();
        }
        return key;
    }

    private static void syncTrackedFromProgressLocked(Map<String, Object> lib, Map<String, Object> norm) {
        String key = Json.str(norm, "key");
        String mt = Json.str(norm, "mediaType").toLowerCase(Locale.ROOT);
        if (key.isEmpty() || mt.isEmpty()) return;
        int progNum = parseWholeInt(
            "anime".equals(mt)
                ? (!Json.str(norm, "episode").isEmpty() ? Json.str(norm, "episode") : Json.str(norm, "progressValue"))
                : (!Json.str(norm, "chapter").isEmpty() ? Json.str(norm, "chapter") : Json.str(norm, "progressValue"))
        );
        if (progNum <= 0) return;

        Map<String, Object> tracked = new LinkedHashMap<>(Json.asMap(lib.get("trackedItems")));
        Map<String, Object> existing = Json.asMap(tracked.get(key));
        Map<String, Object> next = new LinkedHashMap<>(existing);
        next.put("key", key);
        next.put("mediaType", mt);
        if (!Json.str(norm, "title").isEmpty()) next.put("title", Json.str(norm, "title"));
        if (!Json.str(norm, "coverUrl").isEmpty()) next.put("coverUrl", Json.str(norm, "coverUrl"));
        if (!Json.str(norm, "coverDirectUrl").isEmpty()) next.put("coverDirectUrl", Json.str(norm, "coverDirectUrl"));
        int alId = Json.numInt(norm.get("anilistId"), 0);
        if (alId > 0) next.put("anilistId", alId);
        int malId = Json.numInt(norm.get("malId"), 0);
        if (malId > 0) next.put("malId", malId);
        int totalCount = Json.numInt(norm.get("episodeCount"), Json.numInt(next.get("totalCount"), 0));
        if (totalCount > 0) next.put("totalCount", totalCount);

        String activeDefault = "anime".equals(mt) ? "watching" : "reading";
        String curStatus = Json.str(existing, "status").toLowerCase(Locale.ROOT);
        if (curStatus.isEmpty() || curStatus.startsWith("plan_to_")) {
            next.put("status", activeDefault);
        }
        int prevProg = Json.numInt(existing.get("progress"), 0);
        int updatedProg = clampTrackedProgress(Math.max(prevProg, progNum), totalCount);
        next.put("progress", updatedProg);
        if (totalCount > 0 && updatedProg >= totalCount && ("watching".equals(Json.str(next, "status")) || "reading".equals(Json.str(next, "status")))) {
            next.put("status", "completed");
        }
        next.put("updatedAt", System.currentTimeMillis());
        tracked.put(key, normalizeEntry(next, true));
        lib.put("trackedItems", tracked);
    }

    private static int parseWholeInt(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return (int) Math.floor(Double.parseDouble(s.trim()));
        } catch (Exception e) {
            return 0;
        }
    }

    public synchronized Map<String, Object> importBackup(Map<String, Object> payload, boolean merge) throws IOException {
        Map<String, Object> sourceLib = payload.containsKey("library")
            ? Json.asMap(payload.get("library"))
            : payload;
        List<Object> rawCont = Json.asList(sourceLib.get("continueItems"));
        List<Object> rawMarks = Json.asList(sourceLib.get("bookmarks"));

        if (!payload.containsKey("continueItems") && !payload.containsKey("bookmarks") && !payload.containsKey("trackedItems") && !payload.containsKey("library")) {
            throw new IllegalArgumentException("Invalid backup JSON: expected continueItems, bookmarks, or trackedItems");
        }

        Map<String, Map<String, Object>> contByKey = new LinkedHashMap<>();
        Map<String, Map<String, Object>> marksByKey = new LinkedHashMap<>();

        if (merge) {
            Map<String, Object> cur = loadLibrary();
            for (Object obj : Json.asList(cur.get("continueItems"))) {
                Map<String, Object> m = normalizeEntry(Json.asMap(obj), false);
                String k = Json.str(m, "key");
                if (!k.isEmpty()) contByKey.put(k, m);
            }
            for (Object obj : Json.asList(cur.get("bookmarks"))) {
                Map<String, Object> m = normalizeEntry(Json.asMap(obj), true);
                String k = Json.str(m, "key");
                if (!k.isEmpty()) marksByKey.put(k, m);
            }
        }

        int importedCont = 0;
        for (Object obj : rawCont) {
            Map<String, Object> incoming = normalizeEntry(Json.asMap(obj), false);
            String k = Json.str(incoming, "key");
            if (k.isEmpty()) continue;
            Map<String, Object> existing = contByKey.get(k);
            if (existing != null) {
                long incTs = Json.numLong(incoming.get("updatedAt"), 0L);
                long curTs = Json.numLong(existing.get("updatedAt"), 0L);
                if (incTs >= curTs) {
                    Map<String, Object> combined = new LinkedHashMap<>(existing);
                    combined.putAll(incoming);
                    contByKey.put(k, normalizeEntry(combined, false));
                }
            } else {
                contByKey.put(k, incoming);
            }
            importedCont++;
        }

        int importedMarks = 0;
        for (Object obj : rawMarks) {
            Map<String, Object> incoming = normalizeEntry(Json.asMap(obj), true);
            String k = Json.str(incoming, "key");
            if (k.isEmpty()) continue;
            marksByKey.putIfAbsent(k, incoming);
            importedMarks++;
        }

        List<Map<String, Object>> finalCont = new ArrayList<>(contByKey.values());
        finalCont.sort((a, b) -> Long.compare(
            Json.numLong(b.get("updatedAt"), 0L),
            Json.numLong(a.get("updatedAt"), 0L)
        ));
        if (finalCont.size() > 60) {
            finalCont = new ArrayList<>(finalCont.subList(0, 60));
        }

        List<Map<String, Object>> finalMarks = new ArrayList<>(marksByKey.values());
        finalMarks.sort((a, b) -> Long.compare(
            Json.numLong(b.get("savedAt"), 0L),
            Json.numLong(a.get("savedAt"), 0L)
        ));

        Map<String, Object> next = new LinkedHashMap<>();
        next.put("continueItems", finalCont);
        next.put("bookmarks", finalMarks);
        Map<String, Object> mergedTracked = new LinkedHashMap<>();
        if (merge) {
            mergedTracked.putAll(Json.asMap(loadLibrary().get("trackedItems")));
        }
        for (Map.Entry<String, Object> e : Json.asMap(sourceLib.get("trackedItems")).entrySet()) {
            Map<String, Object> val = normalizeEntry(Json.asMap(e.getValue()), true);
            String tk = !Json.str(val, "key").isEmpty() ? Json.str(val, "key") : e.getKey();
            if (!tk.isEmpty()) {
                val.put("key", tk);
                mergedTracked.put(tk, val);
            }
        }
        next.put("trackedItems", mergedTracked);
        persistLibrary(next);

        if (payload.get("config") instanceof Map<?, ?> cfgMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typedCfg = (Map<String, Object>) cfgMap;
            saveConfig(typedCfg);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("importedContinue", importedCont);
        result.put("importedBookmarks", importedMarks);
        result.put("library", loadLibrary());
        return result;
    }

    private static Map<String, Object> normalizeEntry(Map<String, Object> raw, boolean bookmark) {
        Map<String, Object> m = new LinkedHashMap<>(raw);
        String key = Json.str(m, "key");
        String mediaType = Json.str(m, "mediaType").toLowerCase(Locale.ROOT);

        // Preserve & re-register proxied cover tokens across restarts
        String coverDirect = Json.str(m, "coverDirectUrl");
        String coverReferer = Json.str(m, "coverReferer");
        String coverOrigin = Json.str(m, "coverOrigin");
        String coverUrl = Json.str(m, "coverUrl");

        if (coverUrl.startsWith("/api/proxy/asset?t=")) {
            String tok = coverUrl.substring("/api/proxy/asset?t=".length());
            int amp = tok.indexOf('&');
            if (amp >= 0) tok = tok.substring(0, amp);
            HttpSupport.ProxyTarget target = HttpSupport.resolveToken(tok);
            if (target != null && !target.url().isBlank()) {
                coverDirect = target.url();
                coverReferer = target.referer();
                coverOrigin = target.origin();
                m.put("coverDirectUrl", coverDirect);
                if (!coverReferer.isEmpty()) m.put("coverReferer", coverReferer);
                if (!coverOrigin.isEmpty()) m.put("coverOrigin", coverOrigin);
            }
        }
        if (!coverDirect.isEmpty()) {
            String tok = HttpSupport.registerProxyTarget(coverDirect, coverReferer, coverOrigin, false, false);
            if (!tok.isEmpty()) {
                m.put("coverUrl", "/api/proxy/asset?t=" + tok);
            }
        }

        if (!bookmark) {
            if ("anime".equals(mediaType)) {
                if (Json.str(m, "episode").isEmpty() && !Json.str(m, "progressValue").isEmpty()) {
                    m.put("episode", Json.str(m, "progressValue"));
                }
            } else if (!mediaType.isEmpty()) {
                String comicId = !Json.str(m, "mangadexId").isEmpty()
                    ? Json.str(m, "mangadexId")
                    : key.replaceFirst("^comic:", "");
                if (Json.str(m, "source").isEmpty()) {
                    m.put("source", inferSourceFromId(comicId, Json.str(m, "chapterId")));
                }
                if (Json.str(m, "chapter").isEmpty() && !Json.str(m, "progressValue").isEmpty()) {
                    m.put("chapter", Json.str(m, "progressValue"));
                }
                if (Json.str(m, "group").isEmpty()) {
                    String lbl = Json.str(m, "progressLabel");
                    int bullet = lbl.indexOf('\u00b7');
                    if (bullet < 0) bullet = lbl.indexOf('\u2022');
                    if (bullet >= 0 && bullet + 1 < lbl.length()) {
                        String grp = lbl.substring(bullet + 1).trim();
                        int nextDot = grp.indexOf('\u00b7');
                        if (nextDot >= 0) grp = grp.substring(0, nextDot).trim();
                        m.put("group", grp);
                    }
                }
            }
        }
        if (m.containsKey("progress") || m.containsKey("totalCount")) {
            int totalCount = Math.max(0, Json.numInt(m.get("totalCount"), 0));
            if (totalCount > 0) m.put("totalCount", totalCount);
            if (m.containsKey("progress")) {
                int clamped = clampTrackedProgress(Json.numInt(m.get("progress"), 0), totalCount);
                m.put("progress", clamped);
                if (totalCount > 0 && clamped >= totalCount) {
                    String st = Json.str(m, "status").toLowerCase(Locale.ROOT);
                    if ("watching".equals(st) || "reading".equals(st)) {
                        m.put("status", "completed");
                    }
                }
            }
        }
        return m;
    }

    private static int clampTrackedProgress(int progress, int totalCount) {
        int p = Math.max(0, progress);
        return totalCount > 0 ? Math.min(p, totalCount) : p;
    }

    private static String inferSourceFromId(String comicId, String chapterId) {
        String id = !chapterId.isEmpty() ? chapterId : comicId;
        if (id.startsWith("at:")) return "atsu";
        if (id.startsWith("wc:")) return "weebcentral";
        if (id.startsWith("mp:")) return "mangapill";
        if (!id.isEmpty()) return "mangadex";
        return "";
    }

    public synchronized Map<String, Object> removeItem(String key, String listType) throws IOException {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Missing item key");
        Map<String, Object> lib = loadLibrary();
        String target = listType == null ? "all" : listType.trim().toLowerCase(Locale.ROOT);

        if ("all".equals(target) || "continue".equals(target)) {
            List<Map<String, Object>> cont = new ArrayList<>();
            for (Object obj : Json.asList(lib.get("continueItems"))) {
                Map<String, Object> existing = Json.asMap(obj);
                if (!key.equals(Json.str(existing, "key"))) {
                    cont.add(existing);
                }
            }
            lib.put("continueItems", cont);
        }

        if ("all".equals(target) || "bookmark".equals(target)) {
            List<Map<String, Object>> marks = new ArrayList<>();
            for (Object obj : Json.asList(lib.get("bookmarks"))) {
                Map<String, Object> existing = Json.asMap(obj);
                if (!key.equals(Json.str(existing, "key"))) {
                    marks.add(existing);
                }
            }
            lib.put("bookmarks", marks);
        }

        if ("all".equals(target) || "tracked".equals(target)) {
            Map<String, Object> tracked = new LinkedHashMap<>(Json.asMap(lib.get("trackedItems")));
            tracked.remove(key);
            lib.put("trackedItems", tracked);
        }

        persistLibrary(lib);
        return loadLibrary();
    }

    public synchronized Map<String, Object> clearHistory() throws IOException {
        Map<String, Object> lib = loadLibrary();
        lib.put("continueItems", List.of());
        persistLibrary(lib);
        HttpSupport.writeUtf8(aniHstsFile, "");
        return loadLibrary();
    }

    public synchronized List<Map<String, String>> readAniHsts() {
        List<Map<String, String>> list = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(aniHstsFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                String[] parts = line.split("\t", 3);
                if (parts.length >= 3) {
                    list.add(Map.of("episode", parts[0], "id", parts[1], "title", parts[2]));
                }
            }
        } catch (IOException ignored) {}
        return list;
    }

    private void updateAniHsts(String ep, String anilistId, String title) throws IOException {
        String cleanAl = anilistId.replaceFirst("^al:", "").replaceAll(":.*$", "");
        String cleanTitle = title.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        List<String> lines = new ArrayList<>();
        if (Files.exists(aniHstsFile)) {
            for (String line : Files.readAllLines(aniHstsFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                String[] parts = line.split("\t", 3);
                if (parts.length >= 2) {
                    String existingAl = parts[1].replaceFirst("^al:", "").replaceAll(":.*$", "");
                    if (existingAl.equals(cleanAl)) continue;
                }
                lines.add(line);
            }
        }
        lines.add(ep + "\tal:" + cleanAl + "\t" + cleanTitle);
        Files.write(aniHstsFile, lines, StandardCharsets.UTF_8);
    }

    private void persistLibrary(Map<String, Object> lib) throws IOException {
        Map<String, Object> clean = new LinkedHashMap<>();
        clean.put("continueItems", lib.getOrDefault("continueItems", List.of()));
        clean.put("bookmarks", lib.getOrDefault("bookmarks", List.of()));
        clean.put("trackedItems", lib.getOrDefault("trackedItems", Map.of()));
        HttpSupport.writeUtf8(libraryFile, Json.stringify(clean));
    }
}
