package app.psi.reader;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Atsu (https://atsu.moe) client providing fast Typesense search across 41,000+ comics,
 * full multi-scanlation-group chapter lists, and high-res CDN page extraction.
 */
public final class AtsuClient {
    public static final String BASE = "https://atsu.moe";
    public static final String CDN = "https://cdn.atsu.moe";
    private static final long CACHE_TTL_MS = 4 * 60 * 1000L;

    private record CacheEntry(long expiresAt, Object value) {}
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final Map<String, Object> pageLocks = new ConcurrentHashMap<>();
    private final ExecutorService exec = Executors.newCachedThreadPool();

    @SuppressWarnings("unchecked")
    public Map<String, Object> browse(String type, String query, String sort, int page, int limit)
            throws IOException, InterruptedException {
        int safeLimit = Math.max(1, Math.min(limit, 36));
        int safePage = Math.max(1, page);
        String qClean = query == null ? "" : query.trim();

        String cacheKey = "at|browse|" + type + "|" + qClean + "|" + sort + "|" + safePage + "|" + safeLimit;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        StringBuilder filter = new StringBuilder("hidden:=false&&isAdult:=false");
        String normType = type == null ? "all" : type.toLowerCase(Locale.ROOT);
        switch (normType) {
            case "manhwa" -> filter.append("&&type:=[Manwha,Manhwa]");
            case "manga" -> filter.append("&&type:=Manga");
            case "manhua" -> filter.append("&&type:=Manhua");
            default -> {}
        }

        String sortBy;
        if (!qClean.isEmpty()) {
            sortBy = "_text_match:desc,views:desc";
        } else {
            sortBy = switch (sort == null ? "" : sort) {
                case "latestUploadedChapter", "latest" -> "dateAdded:desc";
                case "rating" -> "mbRating:desc";
                default -> "views:desc";
            };
        }

        StringBuilder url = new StringBuilder(BASE)
            .append("/collections/manga/documents/search")
            .append("?q=").append(HttpSupport.urlEncode(qClean.isEmpty() ? "*" : qClean))
            .append("&query_by=title,englishTitle,otherNames,acronyms")
            .append("&filter_by=").append(HttpSupport.urlEncode(filter.toString()))
            .append("&sort_by=").append(HttpSupport.urlEncode(sortBy))
            .append("&page=").append(safePage)
            .append("&per_page=").append(safeLimit);

        String raw = HttpSupport.httpGetText(url.toString(), HttpSupport.APP_UA, null, null, Duration.ofSeconds(12));
        Map<String, Object> json = Json.asMap(Json.parse(raw));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object hitObj : Json.asList(json.get("hits"))) {
            Map<String, Object> doc = Json.asMap(Json.asMap(hitObj).get("document"));
            if (!doc.isEmpty()) items.add(normalizeDoc(doc));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("source", "atsu");
        out.put("total", Json.numInt(json.get("found"), items.size()));
        out.put("page", safePage);
        out.put("limit", safeLimit);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> detail(String rawId) throws IOException, InterruptedException {
        String id = stripPrefix(rawId);
        String cacheKey = "at|detail|" + id;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        // Fetch Typesense metadata document + mangaPage scanlators concurrently
        Future<Map<String, Object>> mpFut = exec.submit(() -> {
            try { return fetchMangaPage(id); }
            catch (Exception e) { return Map.<String, Object>of(); }
        });

        String docUrl = BASE + "/collections/manga/documents/search?q=*&query_by=title&filter_by="
            + HttpSupport.urlEncode("id:=" + id) + "&per_page=1";
        String docRaw = HttpSupport.httpGetText(docUrl, HttpSupport.APP_UA, null, null, Duration.ofSeconds(10));
        Map<String, Object> docJson = Json.asMap(Json.parse(docRaw));
        List<Object> hits = Json.asList(docJson.get("hits"));
        Map<String, Object> doc = hits.isEmpty() ? Map.of() : Json.asMap(Json.asMap(hits.get(0)).get("document"));

        Map<String, Object> out = new LinkedHashMap<>(normalizeDoc(doc));
        if (out.isEmpty()) {
            out.put("mangadexId", "at:" + id);
            out.put("source", "atsu");
            out.put("mediaType", "manhwa");
            out.put("title", id);
        }
        String wcId = Json.str(doc, "weebCentralId");
        if (!wcId.isEmpty()) out.put("weebCentralId", wcId);

        try {
            Map<String, Object> mp = mpFut.get(8, TimeUnit.SECONDS);
            out.put("scanlators", extractScanlators(mp));
        } catch (Exception ignored) {
            out.put("scanlators", List.of());
        }

        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> chapters(String rawId, String order) throws IOException, InterruptedException {
        String id = stripPrefix(rawId);
        String cacheKey = "at|chapters|" + id;
        Map<String, Object> baseData = (Map<String, Object>) getCached(cacheKey);

        if (baseData == null) {
            Future<Map<String, Object>> mpFut = exec.submit(() -> {
                try { return fetchMangaPage(id); }
                catch (Exception e) { return Map.<String, Object>of(); }
            });
            String chRaw = HttpSupport.httpGetText(
                BASE + "/api/manga/allChapters?mangaId=" + HttpSupport.urlEncode(id),
                HttpSupport.APP_UA, null, null, Duration.ofSeconds(12)
            );
            Map<String, Object> mp = Map.of();
            try { mp = mpFut.get(8, TimeUnit.SECONDS); } catch (Exception ignored) {}
            List<Map<String, Object>> scanlators = extractScanlators(mp);
            Map<String, String> scanNames = new HashMap<>();
            for (Map<String, Object> sc : scanlators) {
                scanNames.put(Json.str(sc, "id"), Json.str(sc, "name"));
            }

            Map<String, Object> chJson = Json.asMap(Json.parse(chRaw));
            List<Map<String, Object>> chapters = new ArrayList<>();
            for (Object cObj : Json.asList(chJson.get("chapters"))) {
                Map<String, Object> c = Json.asMap(cObj);
                String chId = Json.str(c, "id");
                String scanId = Json.str(c, "scanlationMangaId");
                String rawTitle = Json.str(c, "title");
                Object numObj = c.get("number");
                String numStr = formatChapterNumber(numObj);
                String group = scanNames.getOrDefault(scanId, scanId.isEmpty() ? "Official" : "Scanlation");

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", "at:" + id + "/" + chId);
                entry.put("chapter", numStr);
                entry.put("chapterNum", Json.numDouble(numObj, 0.0));
                entry.put("volume", "");
                entry.put("title", cleanChapterTitle(rawTitle, numStr));
                entry.put("language", "en");
                entry.put("pages", Json.numInt(c.get("pageCount"), 0));
                entry.put("externalUrl", "");
                entry.put("readable", true);
                entry.put("scanId", scanId);
                entry.put("group", group);
                entry.put("createdAt", c.get("createdAt") instanceof Number n ? n.longValue() : 0L);
                entry.put("publishAt", String.valueOf(entry.get("createdAt")));
                chapters.add(entry);
            }

            baseData = new LinkedHashMap<>();
            baseData.put("mangaId", "at:" + id);
            baseData.put("source", "atsu");
            baseData.put("scanlators", scanlators);
            baseData.put("chapters", chapters);
            cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, baseData));
        }

        List<Map<String, Object>> sorted = new ArrayList<>((List<Map<String, Object>>) baseData.get("chapters"));
        boolean desc = "desc".equalsIgnoreCase(order);
        sorted.sort((a, b) -> {
            double na = Json.numDouble(a.get("chapterNum"), 0.0);
            double nb = Json.numDouble(b.get("chapterNum"), 0.0);
            int cmp = desc ? Double.compare(nb, na) : Double.compare(na, nb);
            if (cmp != 0) return cmp;
            return Json.str(a, "group").compareToIgnoreCase(Json.str(b, "group"));
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangaId", "at:" + id);
        out.put("source", "atsu");
        out.put("total", sorted.size());
        out.put("hostedCount", sorted.size());
        out.put("scanlators", baseData.get("scanlators"));
        out.put("chapters", sorted);
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> pages(String rawChapterId) throws IOException, InterruptedException {
        String clean = stripPrefix(rawChapterId);
        int slash = clean.indexOf('/');
        if (slash <= 0 || slash >= clean.length() - 1) {
            throw new IllegalArgumentException("Invalid Atsu chapter id: " + rawChapterId);
        }
        String mangaId = clean.substring(0, slash);
        String chapterId = clean.substring(slash + 1);

        String cacheKey = "at|pages|" + mangaId + "|" + chapterId;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String url = BASE + "/api/read/chapter?mangaId=" + HttpSupport.urlEncode(mangaId)
            + "&chapterId=" + HttpSupport.urlEncode(chapterId);
        String raw = HttpSupport.httpGetText(url, HttpSupport.APP_UA, null, null, Duration.ofSeconds(15));
        Map<String, Object> json = Json.asMap(Json.parse(raw));
        Map<String, Object> rc = Json.asMap(json.get("readChapter"));

        List<String> pages = new ArrayList<>();
        for (Object pObj : Json.asList(rc.get("pages"))) {
            String imgPath = Json.str(Json.asMap(pObj), "image");
            if (imgPath.isEmpty()) continue;
            String abs = imgPath.startsWith("http") ? imgPath : (CDN + (imgPath.startsWith("/") ? "" : "/") + imgPath);
            pages.add(proxyImg(abs));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chapterId", rawChapterId);
        out.put("source", "atsu");
        out.put("pageCount", pages.size());
        out.put("pages", pages);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fetchMangaPage(String id) throws IOException, InterruptedException {
        String cacheKey = "at|mp|" + id;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;
        Object lock = pageLocks.computeIfAbsent(id, k -> new Object());
        synchronized (lock) {
            cached = getCached(cacheKey);
            if (cached != null) return (Map<String, Object>) cached;
            String raw = HttpSupport.httpGetText(
                BASE + "/api/manga/page?id=" + HttpSupport.urlEncode(id),
                HttpSupport.APP_UA, null, null, Duration.ofSeconds(12)
            );
            Map<String, Object> mp = Json.asMap(Json.asMap(Json.parse(raw)).get("mangaPage"));
            cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, mp));
            return mp;
        }
    }

    private static List<Map<String, Object>> extractScanlators(Map<String, Object> mp) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Object sObj : Json.asList(mp.get("scanlators"))) {
            Map<String, Object> s = Json.asMap(sObj);
            String sid = Json.str(s, "id");
            String name = Json.str(s, "name");
            if (sid.isEmpty() || name.isEmpty()) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", sid);
            item.put("name", name);
            item.put("chapterCount", Json.numInt(s.get("chapterCount"), 0));
            list.add(item);
        }
        return list;
    }

    private static Map<String, Object> normalizeDoc(Map<String, Object> doc) {
        if (doc == null || doc.isEmpty()) return Map.of();
        String id = Json.str(doc, "id");
        String rawType = Json.str(doc, "type").toLowerCase(Locale.ROOT);
        String mediaType = switch (rawType) {
            case "manwha", "manhwa", "webtoon" -> "manhwa";
            case "manhua" -> "manhua";
            default -> "manga";
        };
        String poster = !Json.str(doc, "posterMedium").isEmpty()
            ? Json.str(doc, "posterMedium")
            : Json.str(doc, "poster");
        String coverUrl = "";
        if (!poster.isEmpty()) {
            String abs = poster.startsWith("http") ? poster : (BASE + (poster.startsWith("/") ? "" : "/") + poster);
            coverUrl = proxyImg(abs);
        }

        double rating = Json.numDouble(doc.get("mbRating"), 0.0);
        int avgScore = rating > 0 ? (int) Math.round(rating * 10.0) : 0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangadexId", "at:" + id);
        out.put("source", "atsu");
        out.put("mediaType", mediaType);
        out.put("title", !Json.str(doc, "englishTitle").isEmpty() ? Json.str(doc, "englishTitle") : Json.str(doc, "title"));
        out.put("coverUrl", coverUrl);
        out.put("status", Json.str(doc, "status").toUpperCase(Locale.ROOT));
        out.put("seasonYear", Json.numInt(doc.get("year"), Json.numInt(doc.get("releaseYear"), 0)));
        out.put("lastChapter", String.valueOf(Json.numInt(doc.get("chapterCount"), 0)));
        out.put("averageScore", avgScore);
        out.put("authors", Json.asList(doc.get("authors")));
        out.put("genres", Json.asList(doc.get("tags")));
        out.put("description", Json.str(doc, "synopsis"));
        return out;
    }

    private static String proxyImg(String directUrl) {
        String tok = HttpSupport.registerProxyTarget(directUrl, null, null, false, false);
        return "/api/proxy/asset?t=" + tok;
    }

    private static String stripPrefix(String id) {
        return id != null && id.startsWith("at:") ? id.substring(3) : (id == null ? "" : id);
    }

    private static String formatChapterNumber(Object numObj) {
        if (numObj instanceof Number n) {
            double d = n.doubleValue();
            if (d == Math.rint(d)) return String.valueOf((long) d);
            return String.valueOf(d);
        }
        return numObj == null ? "" : String.valueOf(numObj);
    }

    private static String cleanChapterTitle(String title, String numStr) {
        if (title == null) return "";
        String t = title.trim();
        if (t.equalsIgnoreCase("Chapter " + numStr) || t.equalsIgnoreCase("Ch." + numStr) || t.equalsIgnoreCase("Ch. " + numStr)) {
            return "";
        }
        return t.replaceFirst("(?i)^Chapter\\s+" + java.util.regex.Pattern.quote(numStr) + "\\s*[:\\-—]?\\s*", "").trim();
    }

    private Object getCached(String key) {
        CacheEntry e = cache.get(key);
        if (e == null) return null;
        if (System.currentTimeMillis() > e.expiresAt()) {
            cache.remove(key);
            return null;
        }
        return e.value();
    }
}
