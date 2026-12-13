package app.psi.reader;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Consumet-compatible MangaPill extractor (https://mangapill.com) serving as a built-in
 * mirror source without depending on the DMCA-blocked api.consumet.org host.
 */
public final class MangaPillClient {
    public static final String BASE = "https://mangapill.com";
    private static final long CACHE_TTL_MS = 4 * 60 * 1000L;

    private static final Pattern SEARCH_CARD = Pattern.compile(
        "<a href=\"/manga/([^\"]+)\"[^>]*>\\s*<figure[^>]*>[\\s\\S]*?(?:data-src|src)=\"([^\"]*)\"[\\s\\S]*?<div class=\"mt-3 font-black leading-tight line-clamp-2\">([^<]+)</div>"
    );
    private static final Pattern DETAIL_TITLE = Pattern.compile("<h1[^>]*>([^<]+)</h1>");
    private static final Pattern DETAIL_DESC = Pattern.compile("<p class=\"text-sm text--secondary\">([\\s\\S]*?)</p>");
    private static final Pattern DETAIL_COVER = Pattern.compile("<img[^>]+(?:data-src|src)=\"(https?://[^\"]+)\"[^>]*class=\"[^\"]*object-cover[^\"]*\"");
    private static final Pattern DETAIL_TYPE = Pattern.compile("<label[^>]*>Type</label>\\s*<div[^>]*>([^<]+)</div>");
    private static final Pattern DETAIL_STATUS = Pattern.compile("<label[^>]*>Status</label>\\s*<div[^>]*>([^<]+)</div>");
    private static final Pattern DETAIL_YEAR = Pattern.compile("<label[^>]*>Year</label>\\s*<div[^>]*>([^<]+)</div>");
    private static final Pattern DETAIL_GENRE = Pattern.compile("href=\"/search\\?genre=[^\"]*\"[^>]*>([^<]+)</a>");
    private static final Pattern CHAPTER_LINK = Pattern.compile("href=\"(/chapters/([^\"]+))\"[^>]*>([^<]+)</a>");
    private static final Pattern PAGE_IMG = Pattern.compile("<img[^>]+data-src=\"(https?://[^\"]+)\"");

    private record CacheEntry(long expiresAt, Object value) {}
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public Map<String, Object> browse(String type, String query, int page) throws IOException, InterruptedException {
        String q = (query == null || query.isBlank()) ? defaultQueryForType(type) : query.trim();
        int safePage = Math.max(1, page);
        String cacheKey = "mp|browse|" + type + "|" + q + "|" + safePage;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String url = BASE + "/search?q=" + HttpSupport.urlEncode(q) + "&page=" + safePage;
        if ("manga".equalsIgnoreCase(type)) url += "&type=manga";
        else if ("manhua".equalsIgnoreCase(type)) url += "&type=manhua";

        String html = HttpSupport.httpGetText(url, HttpSupport.BROWSER_UA, BASE + "/", BASE, Duration.ofSeconds(15));
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        Matcher m = SEARCH_CARD.matcher(html);
        while (m.find()) {
            String id = m.group(1);
            if (!seen.add(id)) continue;
            String img = m.group(2);
            String title = decodeHtml(m.group(3));
            if (title.isEmpty()) title = id.replaceAll("^\\d+/", "").replace('-', ' ');
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("mangadexId", "mp:" + id);
            item.put("source", "mangapill");
            item.put("mediaType", (type == null || type.isBlank() || "all".equalsIgnoreCase(type)) ? "manga" : type.toLowerCase(Locale.ROOT));
            item.put("title", title);
            item.put("coverUrl", img.startsWith("http") ? proxyImg(img) : "");
            item.put("status", "");
            item.put("seasonYear", 0);
            item.put("authors", List.of());
            item.put("genres", List.of());
            items.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("source", "mangapill");
        out.put("page", safePage);
        out.put("total", items.size());
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> detail(String rawId) throws IOException, InterruptedException {
        String id = stripPrefix(rawId);
        String cacheKey = "mp|detail|" + id;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String html = HttpSupport.httpGetText(BASE + "/manga/" + id, HttpSupport.BROWSER_UA, BASE + "/", BASE, Duration.ofSeconds(15));
        String title = decodeHtml(firstMatch(DETAIL_TITLE, html, 1));
        String desc = decodeHtml(firstMatch(DETAIL_DESC, html, 1));
        String cover = firstMatch(DETAIL_COVER, html, 1);
        String type = firstMatch(DETAIL_TYPE, html, 1).toLowerCase(Locale.ROOT);
        if (type.isEmpty()) type = "manga";
        String status = firstMatch(DETAIL_STATUS, html, 1).toUpperCase(Locale.ROOT);
        int year = parseIntSafe(firstMatch(DETAIL_YEAR, html, 1));
        List<String> genres = allMatches(DETAIL_GENRE, html, 1);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangadexId", "mp:" + id);
        out.put("source", "mangapill");
        out.put("mediaType", type);
        out.put("title", title);
        out.put("coverUrl", proxyImg(cover));
        out.put("status", status);
        out.put("seasonYear", year);
        out.put("authors", List.of());
        out.put("genres", genres);
        out.put("description", desc);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> chapters(String rawId, String order) throws IOException, InterruptedException {
        String id = stripPrefix(rawId);
        String normOrder = "desc".equalsIgnoreCase(order) ? "desc" : "asc";
        String cacheKey = "mp|chapters|" + id + "|" + normOrder;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String html = fetchMangaHtml(id);
        List<Map<String, Object>> chapters = new ArrayList<>();
        Matcher m = CHAPTER_LINK.matcher(html);
        while (m.find()) {
            String chId = m.group(2);
            String label = decodeHtml(m.group(3)).trim();
            String num = label.replaceAll("(?i)^chapter\\s*", "").trim();

            Map<String, Object> ch = new LinkedHashMap<>();
            ch.put("id", "mp:" + chId);
            ch.put("chapter", num.isEmpty() ? label : num);
            ch.put("volume", "");
            ch.put("title", "");
            ch.put("language", "en");
            ch.put("pages", 1);
            ch.put("externalUrl", "");
            ch.put("readable", true);
            ch.put("group", "MangaPill");
            ch.put("publishAt", "");
            chapters.add(ch);
        }

        if (!"desc".equals(normOrder)) {
            Collections.reverse(chapters);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangaId", rawId);
        out.put("source", "mangapill");
        out.put("total", chapters.size());
        out.put("hostedCount", chapters.size());
        out.put("chapters", chapters);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> pages(String rawChapterId) throws IOException, InterruptedException {
        String chId = stripPrefix(rawChapterId);
        String cacheKey = "mp|pages|" + chId;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String html = HttpSupport.httpGetText(BASE + "/chapters/" + chId, HttpSupport.BROWSER_UA, BASE + "/", BASE, Duration.ofSeconds(10));

        List<String> pages = new ArrayList<>();
        Matcher m = PAGE_IMG.matcher(html);
        while (m.find()) {
            pages.add(proxyImg(m.group(1)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chapterId", rawChapterId);
        out.put("source", "mangapill");
        out.put("pageCount", pages.size());
        out.put("pages", pages);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    private String fetchMangaHtml(String id) throws IOException {
        String cacheKey = "mp|html|" + id;
        Object cached = getCached(cacheKey);
        if (cached instanceof String s) return s;
        String html = HttpSupport.httpGetText(BASE + "/manga/" + id, HttpSupport.BROWSER_UA, BASE + "/", BASE, Duration.ofSeconds(10));
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, html));
        return html;
    }

    private static String defaultQueryForType(String type) {
        if ("manhwa".equalsIgnoreCase(type)) return "leveling";
        if ("manhua".equalsIgnoreCase(type)) return "martial";
        return "chainsaw";
    }

    private static String proxyImg(String directUrl) {
        if (directUrl == null || directUrl.isBlank()) return "";
        String tok = HttpSupport.registerProxyTarget(directUrl, BASE + "/", BASE, false, false);
        return "/api/proxy/asset?t=" + tok;
    }

    private static String stripPrefix(String id) {
        return id != null && id.startsWith("mp:") ? id.substring(3) : (id == null ? "" : id);
    }

    private static String firstMatch(Pattern p, String text, int group) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(group).trim() : "";
    }

    private static List<String> allMatches(Pattern p, String text, int group) {
        List<String> list = new ArrayList<>();
        Matcher m = p.matcher(text);
        while (m.find()) list.add(decodeHtml(m.group(group)));
        return list;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); }
        catch (Exception e) { return 0; }
    }

    private static String decodeHtml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").trim();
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
