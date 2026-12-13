package app.psi.reader;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MangaDex v5 public API client supporting Manga (ja), Manhwa (ko), and Manhua (zh).
 * All cover and chapter page URLs are wrapped through /api/manga/image for reliable loading.
 */
public final class MangaDexClient {
    private static final String BASE = "https://api.mangadex.org";
    private static final long CACHE_TTL_MS = 4 * 60 * 1000L;

    private record CacheEntry(long expiresAt, Object value) {}
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public Map<String, Object> browse(String type, String query, String sort, int page, int limit)
            throws IOException, InterruptedException {
        int safeLimit = Math.max(1, Math.min(limit, 36));
        int safePage = Math.max(1, page);
        int offset = (safePage - 1) * safeLimit;

        String key = "browse|" + type + "|" + query + "|" + sort + "|" + safePage + "|" + safeLimit;
        Object cached = getCached(key);
        if (cached != null) return (Map<String, Object>) cached;

        StringBuilder qs = new StringBuilder();
        qs.append("limit=").append(safeLimit);
        qs.append("&offset=").append(offset);
        qs.append("&includes%5B%5D=cover_art");
        qs.append("&includes%5B%5D=author");
        qs.append("&contentRating%5B%5D=safe");
        qs.append("&contentRating%5B%5D=suggestive");
        qs.append("&hasAvailableChapters=true");
        qs.append("&availableTranslatedLanguage%5B%5D=en");

        if (query != null && !query.isBlank()) {
            qs.append("&title=").append(HttpSupport.urlEncode(query.trim()));
        }
        String origLang = switch (type == null ? "" : type.toLowerCase(Locale.ROOT)) {
            case "manhwa" -> "ko";
            case "manga" -> "ja";
            case "manhua" -> "zh";
            default -> "";
        };
        if (!origLang.isEmpty()) {
            qs.append("&originalLanguage%5B%5D=").append(origLang);
        }
        String orderField = switch (sort == null ? "" : sort) {
            case "latestUploadedChapter", "latest" -> "latestUploadedChapter";
            case "rating" -> "rating";
            default -> "followedCount";
        };
        qs.append("&order%5B").append(orderField).append("%5D=desc");

        String raw = HttpSupport.httpGetText(BASE + "/manga?" + qs, HttpSupport.APP_UA, null, null, Duration.ofSeconds(15));
        Map<String, Object> json = Json.asMap(Json.parse(raw));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object obj : Json.asList(json.get("data"))) {
            items.add(normalizeManga(Json.asMap(obj)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", Json.numInt(json.get("total"), items.size()));
        out.put("page", safePage);
        out.put("limit", safeLimit);
        cache.put(key, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> detail(String id) throws IOException, InterruptedException {
        String key = "detail|" + id;
        Object cached = getCached(key);
        if (cached != null) return (Map<String, Object>) cached;

        String url = BASE + "/manga/" + HttpSupport.urlEncode(id)
            + "?includes%5B%5D=cover_art&includes%5B%5D=author&includes%5B%5D=artist";
        String raw = HttpSupport.httpGetText(url, HttpSupport.APP_UA, null, null, Duration.ofSeconds(15));
        Map<String, Object> json = Json.asMap(Json.parse(raw));
        Map<String, Object> out = normalizeManga(Json.asMap(json.get("data")));
        cache.put(key, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    public Map<String, Object> chapters(String id, String lang, String order, int offset, int limit)
            throws IOException, InterruptedException {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        String sortOrder = "desc".equalsIgnoreCase(order) ? "desc" : "asc";

        StringBuilder qs = new StringBuilder();
        qs.append("limit=").append(safeLimit);
        qs.append("&offset=").append(safeOffset);
        qs.append("&includes%5B%5D=scanlation_group");
        qs.append("&contentRating%5B%5D=safe");
        qs.append("&contentRating%5B%5D=suggestive");
        qs.append("&contentRating%5B%5D=erotica");
        qs.append("&order%5Bvolume%5D=").append(sortOrder);
        qs.append("&order%5Bchapter%5D=").append(sortOrder);
        if (lang != null && !lang.isBlank() && !"all".equalsIgnoreCase(lang)) {
            qs.append("&translatedLanguage%5B%5D=").append(HttpSupport.urlEncode(lang));
        }

        String raw = HttpSupport.httpGetText(
            BASE + "/manga/" + HttpSupport.urlEncode(id) + "/feed?" + qs,
            HttpSupport.APP_UA, null, null, Duration.ofSeconds(15)
        );
        Map<String, Object> json = Json.asMap(Json.parse(raw));
        List<Map<String, Object>> chapters = new ArrayList<>();
        int hostedCount = 0;
        for (Object obj : Json.asList(json.get("data"))) {
            Map<String, Object> ch = Json.asMap(obj);
            Map<String, Object> attr = Json.asMap(ch.get("attributes"));
            String groupName = "";
            for (Object relObj : Json.asList(ch.get("relationships"))) {
                Map<String, Object> rel = Json.asMap(relObj);
                if ("scanlation_group".equals(Json.str(rel, "type"))) {
                    groupName = Json.str(Json.asMap(rel.get("attributes")), "name");
                    break;
                }
            }
            int pages = Json.numInt(attr.get("pages"), 0);
            String extUrl = Json.str(attr, "externalUrl");
            boolean readable = pages > 0 && extUrl.isEmpty();
            if (readable) hostedCount++;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", Json.str(ch, "id"));
            item.put("chapter", Json.str(attr, "chapter"));
            item.put("volume", Json.str(attr, "volume"));
            item.put("title", Json.str(attr, "title"));
            item.put("language", Json.str(attr, "translatedLanguage"));
            item.put("pages", pages);
            item.put("externalUrl", extUrl);
            item.put("readable", readable);
            item.put("group", groupName.isEmpty() ? "Independent" : groupName);
            item.put("publishAt", Json.str(attr, "publishAt"));
            chapters.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangaId", id);
        out.put("total", Json.numInt(json.get("total"), chapters.size()));
        out.put("hostedCount", hostedCount);
        out.put("chapters", chapters);
        return out;
    }

    public Map<String, Object> pages(String chapterId, boolean dataSaver) throws IOException, InterruptedException {
        String raw = HttpSupport.httpGetText(
            BASE + "/at-home/server/" + HttpSupport.urlEncode(chapterId),
            HttpSupport.APP_UA, null, null, Duration.ofSeconds(15)
        );
        Map<String, Object> json = Json.asMap(Json.parse(raw));
        String baseUrl = Json.str(json, "baseUrl");
        Map<String, Object> ch = Json.asMap(json.get("chapter"));
        String hash = Json.str(ch, "hash");
        List<Object> files = Json.asList(dataSaver ? ch.get("dataSaver") : ch.get("data"));
        if (files.isEmpty()) {
            files = Json.asList(ch.get("data"));
            dataSaver = false;
        }
        String qualityFolder = dataSaver ? "data-saver" : "data";

        List<String> pageUrls = new ArrayList<>();
        for (Object f : files) {
            String direct = baseUrl + "/" + qualityFolder + "/" + hash + "/" + Json.str(f);
            pageUrls.add("/api/manga/image?url=" + HttpSupport.urlEncode(direct));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chapterId", chapterId);
        out.put("dataSaver", dataSaver);
        out.put("pageCount", pageUrls.size());
        out.put("pages", pageUrls);
        return out;
    }

    private static Map<String, Object> normalizeManga(Map<String, Object> m) {
        String id = Json.str(m, "id");
        Map<String, Object> attr = Json.asMap(m.get("attributes"));
        Map<String, Object> titleMap = Json.asMap(attr.get("title"));
        String title = pickLocalized(titleMap, attr.get("altTitles"));
        String origLang = Json.str(attr, "originalLanguage");
        String mediaType = switch (origLang) {
            case "ko" -> "manhwa";
            case "zh", "zh-hk" -> "manhua";
            default -> "manga";
        };

        String coverFile = "";
        List<String> authors = new ArrayList<>();
        for (Object relObj : Json.asList(m.get("relationships"))) {
            Map<String, Object> rel = Json.asMap(relObj);
            String rType = Json.str(rel, "type");
            if ("cover_art".equals(rType)) {
                coverFile = Json.str(Json.asMap(rel.get("attributes")), "fileName");
            } else if ("author".equals(rType) || "artist".equals(rType)) {
                String name = Json.str(Json.asMap(rel.get("attributes")), "name");
                if (!name.isEmpty() && !authors.contains(name)) authors.add(name);
            }
        }
        String directCover = coverFile.isEmpty()
            ? ""
            : "https://uploads.mangadex.org/covers/" + id + "/" + coverFile + ".512.jpg";
        String coverUrl = directCover.isEmpty() ? "" : "/api/manga/image?url=" + HttpSupport.urlEncode(directCover);

        List<String> genres = new ArrayList<>();
        for (Object tObj : Json.asList(attr.get("tags"))) {
            String tName = Json.str(Json.asMap(Json.path(tObj, "attributes", "name")), "en");
            if (!tName.isEmpty()) genres.add(tName);
        }

        Map<String, Object> descMap = Json.asMap(attr.get("description"));
        String desc = !Json.str(descMap, "en").isEmpty() ? Json.str(descMap, "en") : firstNonEmptyValue(descMap);
        Map<String, Object> links = Json.asMap(attr.get("links"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangadexId", id);
        out.put("anilistId", Json.str(links, "al"));
        out.put("malId", Json.str(links, "mal"));
        out.put("mediaType", mediaType);
        out.put("originalLanguage", origLang);
        out.put("title", title);
        out.put("coverUrl", coverUrl);
        out.put("status", Json.str(attr, "status").toUpperCase(Locale.ROOT));
        out.put("seasonYear", Json.numInt(attr.get("year"), 0));
        out.put("demographic", Json.str(attr, "publicationDemographic"));
        out.put("lastChapter", Json.str(attr, "lastChapter"));
        out.put("authors", authors);
        out.put("genres", genres);
        out.put("description", desc);
        return out;
    }

    private static String pickLocalized(Map<String, Object> titleMap, Object altTitlesObj) {
        if (!Json.str(titleMap, "en").isEmpty()) return Json.str(titleMap, "en");
        for (Object altObj : Json.asList(altTitlesObj)) {
            String en = Json.str(Json.asMap(altObj), "en");
            if (!en.isEmpty()) return en;
        }
        for (String key : List.of("ja-ro", "ko-ro", "zh-ro")) {
            if (!Json.str(titleMap, key).isEmpty()) return Json.str(titleMap, key);
        }
        return firstNonEmptyValue(titleMap);
    }

    private static String firstNonEmptyValue(Map<String, Object> map) {
        for (Object v : map.values()) {
            String s = Json.str(v);
            if (!s.isEmpty()) return s;
        }
        return "";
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
