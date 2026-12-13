package app.psi.reader;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WeebCentral extractor covering Manhwa, Manga, and Manhua catalogs, full chapter lists,
 * and high-res chapter page images proxied with required Referer headers.
 */
public final class WeebCentralClient {
    public static final String BASE = "https://weebcentral.com";
    private static final long CACHE_TTL_MS = 4 * 60 * 1000L;

    private static final Pattern SERIES_LINK = Pattern.compile("href=\"https://weebcentral\\.com/series/([A-Z0-9]+)/([^\"/?#]+)\"");
    private static final Pattern COVER_SRC = Pattern.compile("(?:srcset|src)=\"(https://temp\\.compsci88\\.com/cover/[^\"]+)\"");
    private static final Pattern YEAR_PAT = Pattern.compile("<strong>Year:</strong>\\s*<span>([^<]+)</span>");
    private static final Pattern STATUS_PAT = Pattern.compile("<strong>Status:</strong>\\s*<span>([^<]+)</span>");
    private static final Pattern TYPE_PAT = Pattern.compile("<strong>Type:</strong>\\s*<span>([^<]+)</span>");
    private static final Pattern TAG_SPAN_PAT = Pattern.compile("<strong>Tag\\(s\\):\\s*</strong>([\\s\\S]*?)</div>");
    private static final Pattern AUTHOR_PAT = Pattern.compile("search\\?author=[^\"]*\"[^>]*>([^<]+)</a>");
    private static final Pattern SPAN_TEXT = Pattern.compile("<span>([^<]+)</span>");

    private static final Pattern DETAIL_TITLE = Pattern.compile("<h1[^>]*>([^<]+)</h1>");
    private static final Pattern DETAIL_DESC = Pattern.compile("Description</strong>\\s*<p[^>]*>([\\s\\S]*?)</p>");
    private static final Pattern DETAIL_TYPE = Pattern.compile("<strong>Type:\\s*</strong>\\s*<a[^>]*>([^<]+)</a>");
    private static final Pattern DETAIL_STATUS = Pattern.compile("<strong>Status:\\s*</strong>\\s*<a[^>]*>([^<]+)</a>");
    private static final Pattern DETAIL_YEAR = Pattern.compile("<strong>Released:\\s*</strong>\\s*<span>([^<]+)</span>");
    private static final Pattern DETAIL_ANIME = Pattern.compile("<strong>Anime Adaptation:\\s*</strong>\\s*<a[^>]*>([^<]+)</a>");
    private static final Pattern DETAIL_TAG = Pattern.compile("included_tag=[^\"]*\"[^>]*>([^<]+)</a>");

    private static final Pattern CHAPTER_ITEM = Pattern.compile(
        "href=\"(?:/chapters/|https://weebcentral\\.com/chapters/)([A-Z0-9]+)\"[^>]*>[\\s\\S]*?<span class=\"\">([^<]+)</span>[\\s\\S]*?(?:datetime=\"([^\"]+)\")?"
    );
    private static final Pattern PAGE_IMG = Pattern.compile("<img[^>]+src=\"(https?://[^\"]+)\"[^>]*alt=\"Page[^\"]*\"");
    private static final Pattern ANY_CDN_IMG = Pattern.compile("<img[^>]+src=\"(https?://[^\"]+)\"");

    private record CacheEntry(long expiresAt, Object value) {}
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public Map<String, Object> browse(String type, String query, String sort, int page, int limit)
            throws IOException, InterruptedException {
        int safeLimit = Math.max(1, Math.min(limit, 32));
        int safePage = Math.max(1, page);
        int offset = (safePage - 1) * safeLimit;

        String cacheKey = "wc|browse|" + type + "|" + query + "|" + sort + "|" + safePage + "|" + safeLimit;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String wcSort = switch (sort == null ? "" : sort) {
            case "latestUploadedChapter", "latest" -> "Latest%20Updates";
            case "rating" -> "Best%20Match";
            default -> "Popularity";
        };
        StringBuilder url = new StringBuilder(BASE)
            .append("/search/data?limit=").append(safeLimit)
            .append("&offset=").append(offset)
            .append("&sort=").append(wcSort)
            .append("&order=Descending")
            .append("&display_mode=Full+Display");

        if (query != null && !query.isBlank()) {
            url.append("&text=").append(HttpSupport.urlEncode(query.trim()));
        }
        String wcType = switch (type == null ? "" : type.toLowerCase(Locale.ROOT)) {
            case "manhwa" -> "Manhwa";
            case "manga" -> "Manga";
            case "manhua" -> "Manhua";
            default -> "";
        };
        if (!wcType.isEmpty()) {
            url.append("&included_type=").append(wcType);
        }

        String html = HttpSupport.httpGetText(url.toString(), HttpSupport.BROWSER_UA, BASE + "/search", BASE, Duration.ofSeconds(15));
        List<Map<String, Object>> items = new ArrayList<>();
        String[] blocks = html.split("<article class=\"bg-base-300 flex gap-4 p-4\">");
        for (int i = 1; i < blocks.length; i++) {
            String block = blocks[i];
            Matcher sm = SERIES_LINK.matcher(block);
            if (!sm.find()) continue;
            String seriesId = sm.group(1);
            String slug = sm.group(2);
            String title = extractTitleFromBlock(block, slug);
            String coverRaw = firstMatch(COVER_SRC, block, 1);
            if (coverRaw.isEmpty()) {
                coverRaw = "https://temp.compsci88.com/cover/normal/" + seriesId + ".webp";
            }
            String coverProxy = proxyImg(coverRaw);
            String itemType = firstMatch(TYPE_PAT, block, 1).toLowerCase(Locale.ROOT);
            if (itemType.isEmpty()) itemType = wcType.isEmpty() ? "manga" : wcType.toLowerCase(Locale.ROOT);
            String status = firstMatch(STATUS_PAT, block, 1).toUpperCase(Locale.ROOT);
            int year = parseIntSafe(firstMatch(YEAR_PAT, block, 1));

            List<String> authors = allMatches(AUTHOR_PAT, block, 1);
            List<String> genres = new ArrayList<>();
            String tagBlock = firstMatch(TAG_SPAN_PAT, block, 1);
            if (!tagBlock.isEmpty()) {
                for (String g : allMatches(SPAN_TEXT, tagBlock, 1)) {
                    genres.add(g.replace(",", "").trim());
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("mangadexId", "wc:" + seriesId + "/" + slug);
            item.put("source", "weebcentral");
            item.put("mediaType", itemType);
            item.put("title", title);
            item.put("coverUrl", coverProxy);
            item.put("status", status);
            item.put("seasonYear", year);
            item.put("authors", authors);
            item.put("genres", genres);
            items.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("source", "weebcentral");
        out.put("page", safePage);
        out.put("limit", safeLimit);
        out.put("total", items.size());
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> detail(String rawId) throws IOException, InterruptedException {
        String clean = stripPrefix(rawId);
        String seriesId = clean.contains("/") ? clean.substring(0, clean.indexOf('/')) : clean;
        String cacheKey = "wc|detail|" + seriesId;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String url = BASE + "/series/" + clean;
        String html = HttpSupport.httpGetText(url, HttpSupport.BROWSER_UA, BASE + "/", BASE, Duration.ofSeconds(15));

        String title = decodeHtml(firstMatch(DETAIL_TITLE, html, 1));
        String desc = decodeHtml(firstMatch(DETAIL_DESC, html, 1));
        String itemType = firstMatch(DETAIL_TYPE, html, 1).toLowerCase(Locale.ROOT);
        if (itemType.isEmpty()) itemType = "manhwa";
        String status = firstMatch(DETAIL_STATUS, html, 1).toUpperCase(Locale.ROOT);
        int year = parseIntSafe(firstMatch(DETAIL_YEAR, html, 1));
        boolean hasAnimeFlag = "yes".equalsIgnoreCase(firstMatch(DETAIL_ANIME, html, 1).trim());

        String coverRaw = firstMatch(COVER_SRC, html, 1);
        if (coverRaw.isEmpty()) coverRaw = "https://temp.compsci88.com/cover/normal/" + seriesId + ".webp";

        List<String> authors = new ArrayList<>();
        for (String a : allMatches(AUTHOR_PAT, html, 1)) {
            String dec = decodeHtml(a);
            if (!authors.contains(dec)) authors.add(dec);
        }
        List<String> genres = new ArrayList<>();
        for (String g : allMatches(DETAIL_TAG, html, 1)) {
            String dec = decodeHtml(g);
            if (!genres.contains(dec)) genres.add(dec);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangadexId", "wc:" + clean);
        out.put("source", "weebcentral");
        out.put("mediaType", itemType);
        out.put("title", title);
        out.put("coverUrl", proxyImg(coverRaw));
        out.put("status", status);
        out.put("seasonYear", year);
        out.put("authors", authors);
        out.put("genres", genres);
        out.put("description", desc);
        out.put("hasAnimeFlag", hasAnimeFlag);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> chapters(String rawId, String order) throws IOException, InterruptedException {
        String clean = stripPrefix(rawId);
        String seriesId = clean.contains("/") ? clean.substring(0, clean.indexOf('/')) : clean;
        String cacheKey = "wc|ch|" + seriesId + "|" + ("desc".equalsIgnoreCase(order) ? "desc" : "asc");
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String url = BASE + "/series/" + seriesId + "/full-chapter-list";
        String html = HttpSupport.httpGetText(url, HttpSupport.BROWSER_UA, BASE + "/series/" + clean, BASE, Duration.ofSeconds(15));

        List<Map<String, Object>> chapters = new ArrayList<>();
        Matcher m = CHAPTER_ITEM.matcher(html);
        while (m.find()) {
            String chId = m.group(1);
            String label = decodeHtml(m.group(2)).trim();
            String pub = m.group(3) != null ? m.group(3) : "";
            String num = label.replaceAll("(?i)^(?:chapter|ch\\.?|episode|ep\\.?)\\s*", "").trim();

            Map<String, Object> ch = new LinkedHashMap<>();
            ch.put("id", "wc:" + chId);
            ch.put("chapter", num.isEmpty() ? label : num);
            ch.put("volume", "");
            ch.put("title", num.equals(label) ? "" : label);
            ch.put("language", "en");
            ch.put("pages", 1);
            ch.put("externalUrl", "");
            ch.put("readable", true);
            ch.put("group", "WeebCentral");
            ch.put("publishAt", pub);
            chapters.add(ch);
        }

        // WeebCentral lists newest chapter first; default ascending order puts Ch 1 first
        if (!"desc".equalsIgnoreCase(order)) {
            Collections.reverse(chapters);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mangaId", rawId);
        out.put("source", "weebcentral");
        out.put("total", chapters.size());
        out.put("hostedCount", chapters.size());
        out.put("chapters", chapters);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> pages(String rawChapterId) throws IOException, InterruptedException {
        String chId = stripPrefix(rawChapterId);
        String cacheKey = "wc|pg|" + chId;
        Object cached = getCached(cacheKey);
        if (cached != null) return (Map<String, Object>) cached;

        String url = BASE + "/chapters/" + chId + "/images?is_prev=False&current_page=1&reading_style=long_strip";
        String html = HttpSupport.httpGetText(url, HttpSupport.BROWSER_UA, BASE + "/chapters/" + chId, BASE, Duration.ofSeconds(15));

        List<String> pages = new ArrayList<>();
        Matcher m = PAGE_IMG.matcher(html);
        while (m.find()) {
            pages.add(proxyImg(m.group(1)));
        }
        if (pages.isEmpty()) {
            Matcher fallback = ANY_CDN_IMG.matcher(html);
            while (fallback.find()) {
                String src = fallback.group(1);
                if (!src.contains("broken_image") && !src.contains("static/images")) {
                    pages.add(proxyImg(src));
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chapterId", rawChapterId);
        out.put("source", "weebcentral");
        out.put("pageCount", pages.size());
        out.put("pages", pages);
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    private static String proxyImg(String directUrl) {
        if (directUrl == null || directUrl.isBlank()) return "";
        String tok = HttpSupport.registerProxyTarget(directUrl, BASE + "/", BASE, false, false);
        return "/api/proxy/asset?t=" + tok;
    }

    private static String stripPrefix(String id) {
        return id != null && id.startsWith("wc:") ? id.substring(3) : (id == null ? "" : id);
    }

    private static String extractTitleFromBlock(String block, String slug) {
        Matcher m = Pattern.compile("class=\"line-clamp-1 link link-hover\">([^<]+)</a>").matcher(block);
        if (m.find()) return decodeHtml(m.group(1)).trim();
        return slug.replace('-', ' ');
    }

    private static String firstMatch(Pattern p, String text, int group) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(group).trim() : "";
    }

    private static List<String> allMatches(Pattern p, String text, int group) {
        List<String> list = new ArrayList<>();
        Matcher m = p.matcher(text);
        while (m.find()) {
            String val = m.group(group).trim();
            if (!val.isEmpty()) list.add(val);
        }
        return list;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); }
        catch (Exception e) { return 0; }
    }

    private static String decodeHtml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&rsquo;", "’")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .trim();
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
