package app.psi.reader;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure java.net HTTP/HTTPS utilities (compatible with Desktop JDK 21 and Android API 26+),
 * MangaDex image proxy allowlisting, and tokenized HLS/asset stream proxy.
 */
public final class HttpSupport {
    public static final String BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    public static final String APP_UA = "PsiReader/1.0";

    private static final int MAX_PROXY_ENTRIES = 6000;
    private static final long MAX_IMG_CACHE_BYTES = 16L * 1024 * 1024;
    private static final long IMG_CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final Map<String, ProxyTarget> TOKEN_TO_TARGET = new ConcurrentHashMap<>();
    private static final Map<String, String> KEY_TO_TOKEN = new ConcurrentHashMap<>();
    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");

    private record CachedImage(byte[] bytes, String contentType, long expiresAt) {}
    private record CachedPlaylist(String raw, long expiresAt) {}
    private static final Map<String, CachedImage> IMG_CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final Map<String, CachedPlaylist> PLAYLIST_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Long> UNHEALTHY_HOSTS = new ConcurrentHashMap<>();
    private static long imgCacheBytes = 0L;

    public record ProxyTarget(String url, String referer, String origin, boolean playlist, boolean vtt, long createdAt) {}

    private HttpSupport() {}

    public static String readUtf8(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    public static void writeUtf8(Path path, String text) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Files.write(path, (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
    }

    public static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return "";
        }
    }

    public static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    public static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return params;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                params.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
            } else if (!pair.isEmpty()) {
                params.put(urlDecode(pair), "");
            }
        }
        return params;
    }

    public static void sendJson(MiniHttpServer.HttpContext ctx, int status, Object payload) throws IOException {
        byte[] bytes = Json.stringify(payload).getBytes(StandardCharsets.UTF_8);
        ctx.setHeader("Cache-Control", "no-store");
        addCors(ctx);
        ctx.sendBytes(status, "application/json; charset=utf-8", bytes);
    }

    public static void addCors(MiniHttpServer.HttpContext ctx) {
        ctx.setHeader("Access-Control-Allow-Origin", "*");
        ctx.setHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        ctx.setHeader("Access-Control-Allow-Headers", "Content-Type, Range");
    }

    public static HttpURLConnection openFollowingRedirects(
            String urlStr,
            String method,
            String ua,
            String referer,
            String origin,
            String range,
            Duration timeout
    ) throws IOException {
        String cur = urlStr;
        int ms = (int) Math.max(1200, timeout.toMillis());
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(Math.min(3500, ms));
            conn.setReadTimeout(ms);
            conn.setUseCaches(true);
            conn.setRequestProperty("User-Agent", ua != null ? ua : BROWSER_UA);
            if (referer != null && !referer.isBlank()) conn.setRequestProperty("Referer", referer);
            if (origin != null && !origin.isBlank()) conn.setRequestProperty("Origin", origin);
            if (range != null && !range.isBlank()) conn.setRequestProperty("Range", range);

            if ("GET".equals(method)) {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isBlank()) throw new IOException("Redirect without Location from " + cur);
                    cur = resolveAbsoluteUrl(URI.create(cur), loc);
                    continue;
                }
            }
            return conn;
        }
        throw new IOException("Too many redirects for " + urlStr);
    }

    public static byte[] httpGetBytes(String url, String ua, String referer, String origin, Duration timeout)
            throws IOException {
        HttpURLConnection conn = openFollowingRedirects(url, "GET", ua, referer, origin, null, timeout);
        boolean err = false;
        try {
            int status = conn.getResponseCode();
            try (InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                byte[] data = stream != null ? readAll(stream) : new byte[0];
                if (status >= 400) {
                    err = true;
                    throw new IOException("HTTP " + status + " from " + url);
                }
                return data;
            }
        } catch (IOException e) {
            err = true;
            throw e;
        } finally {
            if (err) conn.disconnect();
        }
    }

    public static String httpGetText(String url, String ua, String referer, String origin, Duration timeout)
            throws IOException {
        return new String(httpGetBytes(url, ua, referer, origin, timeout), StandardCharsets.UTF_8);
    }

    /**
     * Probes the first bytes of a media segment to verify CDN reachability (e.g., catch HTTP 403/timeout before playback).
     */
    public static int httpProbeSegment(String url, String ua, String referer, String origin, Duration timeout)
            throws IOException {
        String[] ranges = { "bytes=0-63", null };
        for (int attempt = 0; attempt < ranges.length; attempt++) {
            String range = ranges[attempt];
            HttpURLConnection conn = openFollowingRedirects(url, "GET", ua, referer, origin, range, timeout);
            boolean err = false;
            try {
                int status = conn.getResponseCode();
                if (attempt == 0 && (status == 405 || status == 416 || status == 501)) {
                    err = true;
                    continue;
                }
                if (status >= 400) {
                    err = true;
                    throw new IOException("HTTP " + status + " from " + url);
                }
                try (InputStream in = conn.getInputStream()) {
                    if (in != null) {
                        byte[] buf = new byte[64];
                        if (range == null) {
                            err = true; // abort full-body fetch cleanly after confirming readable bytes
                            in.read(buf, 0, 1);
                        } else {
                            int n = 0;
                            while (n < buf.length) {
                                int r = in.read(buf, n, buf.length - n);
                                if (r < 0) break;
                                n += r;
                            }
                        }
                    }
                }
                markHostHealthy(url);
                return status;
            } catch (IOException e) {
                err = true;
                throw e;
            } finally {
                if (err) conn.disconnect();
            }
        }
        throw new IOException("Failed to probe segment " + url);
    }

    public record HttpResponseData(int status, String body) {}

    public static HttpResponseData httpRequest(
            String method,
            String url,
            Map<String, String> headers,
            byte[] bodyBytes,
            Duration timeout
    ) throws IOException {
        int ms = (int) Math.max(3000, timeout.toMillis());
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(Math.min(7000, ms));
        conn.setReadTimeout(ms);
        conn.setRequestProperty("User-Agent", APP_UA);
        conn.setRequestProperty("Accept", "application/json");
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                if (h.getKey() != null && h.getValue() != null) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
        }
        if (bodyBytes != null) {
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }
        }
        try {
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respBody = stream != null ? new String(readAll(stream), StandardCharsets.UTF_8) : "";
            return new HttpResponseData(status, respBody);
        } finally {
            conn.disconnect();
        }
    }

    public static String httpPostJson(String url, String jsonBody, Duration timeout) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(250); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            int ms = (int) Math.max(3000, timeout.toMillis());
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(ms);
            conn.setReadTimeout(ms);
            conn.setRequestProperty("User-Agent", APP_UA);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            try {
                int status = conn.getResponseCode();
                InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = stream != null ? new String(readAll(stream), StandardCharsets.UTF_8) : "";
                if (status >= 400) {
                    throw new IOException("HTTP " + status + " from " + url + ": " + body);
                }
                return body;
            } catch (java.net.UnknownHostException e) {
                last = e;
            } finally {
                conn.disconnect();
            }
        }
        throw last != null ? last : new IOException("Network error contacting " + url);
    }

    public static String registerProxyTarget(String url, String referer, String origin, boolean playlist, boolean vtt) {
        if (url == null || url.isBlank()) return "";
        String key = (playlist ? "P|" : (vtt ? "V|" : "A|")) + url + "|" + safe(referer) + "|" + safe(origin);
        String existing = KEY_TO_TOKEN.get(key);
        if (existing != null && TOKEN_TO_TARGET.containsKey(existing)) {
            return existing;
        }
        if (TOKEN_TO_TARGET.size() > MAX_PROXY_ENTRIES) {
            trimOldTokens();
        }
        String token = shortHash(key);
        TOKEN_TO_TARGET.put(token, new ProxyTarget(url, safe(referer), safe(origin), playlist, vtt, System.currentTimeMillis()));
        KEY_TO_TOKEN.put(key, token);
        return token;
    }

    public static void cachePlaylist(String url, String referer, String origin, String raw) {
        if (url == null || url.isBlank() || raw == null || raw.isBlank()) return;
        String key = url + "|" + safe(referer) + "|" + safe(origin);
        if (PLAYLIST_CACHE.size() > 256) {
            long now = System.currentTimeMillis();
            PLAYLIST_CACHE.entrySet().removeIf(e -> now > e.getValue().expiresAt());
        }
        PLAYLIST_CACHE.put(key, new CachedPlaylist(raw, System.currentTimeMillis() + 45_000L));
    }

    public static void markHostUnhealthy(String urlOrHost) {
        if (urlOrHost == null || urlOrHost.isBlank()) return;
        String host = extractHost(urlOrHost);
        if (!host.isEmpty()) {
            UNHEALTHY_HOSTS.put(host, System.currentTimeMillis() + 2 * 60_000L);
        }
    }

    public static void markHostHealthy(String urlOrHost) {
        if (urlOrHost == null || urlOrHost.isBlank()) return;
        String host = extractHost(urlOrHost);
        if (!host.isEmpty()) {
            UNHEALTHY_HOSTS.remove(host);
        }
    }

    public static String hostOf(String urlOrHost) {
        return urlOrHost == null ? "" : extractHost(urlOrHost);
    }

    public static boolean isHostUnhealthy(String urlOrHost) {
        String host = extractHost(urlOrHost);
        if (host.isEmpty()) return false;
        Long until = UNHEALTHY_HOSTS.get(host);
        if (until == null) return false;
        if (System.currentTimeMillis() > until) {
            UNHEALTHY_HOSTS.remove(host);
            return false;
        }
        return true;
    }

    private static String extractHost(String urlOrHost) {
        try {
            if (urlOrHost.contains("://")) {
                String h = URI.create(urlOrHost).getHost();
                return h == null ? "" : h.toLowerCase(Locale.ROOT);
            }
            return urlOrHost.trim().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    public static ProxyTarget resolveToken(String token) {
        return token == null ? null : TOKEN_TO_TARGET.get(token);
    }

    public static void handleProxyM3u8(MiniHttpServer.HttpContext ctx) throws IOException {
        Map<String, String> q = parseQuery(ctx.rawQuery());
        ProxyTarget target = resolveToken(q.get("t"));
        if (target == null) {
            sendJson(ctx, 404, Map.of("error", "Unknown or expired stream token"));
            return;
        }
        try {
            String key = target.url() + "|" + safe(target.referer()) + "|" + safe(target.origin());
            CachedPlaylist cached = PLAYLIST_CACHE.get(key);
            String raw;
            if (cached != null && System.currentTimeMillis() <= cached.expiresAt()) {
                raw = cached.raw();
            } else {
                raw = httpGetText(target.url(), BROWSER_UA, target.referer(), target.origin(), Duration.ofSeconds(8));
                if (raw.contains("#EXTM3U")) {
                    PLAYLIST_CACHE.put(key, new CachedPlaylist(raw, System.currentTimeMillis() + 45_000L));
                }
            }
            String rewritten = rewriteM3u8(raw, target.url(), target.referer(), target.origin());
            ctx.setHeader("Cache-Control", "no-store");
            addCors(ctx);
            ctx.sendBytes(200, "application/vnd.apple.mpegurl; charset=utf-8", rewritten.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            markHostUnhealthy(target.url());
            sendJson(ctx, 502, Map.of("error", "Failed to fetch playlist: " + e.getMessage()));
        }
    }

    public static void handleProxyAsset(MiniHttpServer.HttpContext ctx) throws IOException {
        Map<String, String> q = parseQuery(ctx.rawQuery());
        String tok = q.get("t");
        ProxyTarget target = resolveToken(tok);
        if (target == null) {
            sendJson(ctx, 404, Map.of("error", "Unknown or expired asset token"));
            return;
        }
        String range = ctx.header("range");
        if (!target.vtt() && !target.playlist() && range == null) {
            CachedImage cached = getCachedImage("tok:" + tok);
            if (cached != null) {
                addCors(ctx);
                ctx.setHeader("Cache-Control", "public, max-age=3600");
                ctx.sendBytes(200, cached.contentType(), cached.bytes());
                return;
            }
        }

        HttpURLConnection conn = null;
        boolean closeUpstream = false;
        boolean streamingStarted = false;
        try {
            String ua = target.url().contains("atsu.moe") ? APP_UA : BROWSER_UA;
            conn = openFollowingRedirects(target.url(), "GET", ua, target.referer(), target.origin(), range, Duration.ofSeconds(18));
            int status = conn.getResponseCode();
            addCors(ctx);
            if (target.vtt() && status < 400) {
                try (InputStream in = conn.getInputStream()) {
                    String rawVtt = in != null ? new String(readAll(in), StandardCharsets.UTF_8) : "";
                    String cleanVtt = normalizeVttPositions(rawVtt);
                    ctx.setHeader("Cache-Control", "no-store");
                    streamingStarted = true;
                    ctx.sendBytes(200, "text/vtt; charset=utf-8", cleanVtt.getBytes(StandardCharsets.UTF_8));
                    return;
                }
            }
            String ct = target.vtt() ? "text/vtt; charset=utf-8" : conn.getContentType();
            if (ct != null && !ct.isBlank()) {
                ctx.setHeader("Content-Type", ct);
                if (ct.toLowerCase(Locale.ROOT).startsWith("image/")) {
                    ctx.setHeader("Cache-Control", "public, max-age=3600");
                }
            }
            String cr = conn.getHeaderField("Content-Range");
            if (cr != null) ctx.setHeader("Content-Range", cr);
            String ar = conn.getHeaderField("Accept-Ranges");
            if (ar != null) ctx.setHeader("Accept-Ranges", ar);

            long len = conn.getContentLengthLong();
            boolean isCacheableImg = status == 200 && range == null && !target.playlist()
                && ct != null && ct.toLowerCase(Locale.ROOT).startsWith("image/")
                && len > 0 && len <= 1_500_000L;

            try (InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                if (status >= 400) {
                    closeUpstream = true;
                    if (!target.vtt() && (status == 403 || status >= 500)) {
                        markHostUnhealthy(target.url());
                    }
                }
                if (in == null) {
                    streamingStarted = true;
                    ctx.sendEmpty(status);
                } else if (isCacheableImg) {
                    byte[] imgBytes = readAll(in);
                    putCachedImage("tok:" + tok, imgBytes, ct);
                    streamingStarted = true;
                    ctx.sendBytes(200, ct, imgBytes);
                } else {
                    streamingStarted = true;
                    ctx.sendStream(status, len, in);
                }
            }
        } catch (Exception e) {
            closeUpstream = true;
            if (!streamingStarted) {
                if (!target.vtt()) markHostUnhealthy(target.url());
                sendJson(ctx, 502, Map.of("error", "Asset proxy error: " + e.getMessage()));
            }
        } finally {
            if (conn != null && closeUpstream) conn.disconnect();
        }
    }

    public static void handleMangaImageProxy(MiniHttpServer.HttpContext ctx) throws IOException {
        Map<String, String> q = parseQuery(ctx.rawQuery());
        String rawUrl = q.get("url");
        if (rawUrl == null || rawUrl.isBlank()) {
            sendJson(ctx, 400, Map.of("error", "Missing url"));
            return;
        }
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (Exception e) {
            sendJson(ctx, 400, Map.of("error", "Invalid url"));
            return;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!isAllowedMangaImageHost(host)) {
            sendJson(ctx, 403, Map.of("error", "Host not allowlisted for manga proxy"));
            return;
        }
        CachedImage cached = getCachedImage("url:" + rawUrl);
        if (cached != null) {
            addCors(ctx);
            ctx.setHeader("Cache-Control", "public, max-age=3600");
            ctx.sendBytes(200, cached.contentType(), cached.bytes());
            return;
        }
        HttpURLConnection conn = null;
        boolean closeUpstream = false;
        try {
            conn = openFollowingRedirects(rawUrl, "GET", APP_UA, null, null, null, Duration.ofSeconds(15));
            int status = conn.getResponseCode();
            addCors(ctx);
            String ct = conn.getContentType();
            String finalCt = (ct != null && !ct.isBlank()) ? ct : "image/jpeg";
            ctx.setHeader("Content-Type", finalCt);
            ctx.setHeader("Cache-Control", "public, max-age=3600");
            long len = conn.getContentLengthLong();
            try (InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                if (status >= 400) closeUpstream = true;
                if (in == null) {
                    ctx.sendEmpty(status);
                } else if (status == 200 && len > 0 && len <= 1_500_000L) {
                    byte[] imgBytes = readAll(in);
                    putCachedImage("url:" + rawUrl, imgBytes, finalCt);
                    ctx.sendBytes(200, finalCt, imgBytes);
                } else {
                    ctx.sendStream(status, len, in);
                }
            }
        } catch (Exception e) {
            closeUpstream = true;
            sendJson(ctx, 502, Map.of("error", "Manga image fetch failed: " + e.getMessage()));
        } finally {
            if (conn != null && closeUpstream) conn.disconnect();
        }
    }

    private static synchronized CachedImage getCachedImage(String key) {
        CachedImage e = IMG_CACHE.get(key);
        if (e == null) return null;
        if (System.currentTimeMillis() > e.expiresAt()) {
            IMG_CACHE.remove(key);
            imgCacheBytes -= e.bytes().length;
            return null;
        }
        return e;
    }

    private static synchronized void putCachedImage(String key, byte[] bytes, String ct) {
        if (bytes == null || bytes.length == 0 || bytes.length > 1_500_000) return;
        CachedImage prev = IMG_CACHE.remove(key);
        if (prev != null) imgCacheBytes -= prev.bytes().length;
        IMG_CACHE.put(key, new CachedImage(bytes, ct != null ? ct : "image/jpeg", System.currentTimeMillis() + IMG_CACHE_TTL_MS));
        imgCacheBytes += bytes.length;
        Iterator<Map.Entry<String, CachedImage>> it = IMG_CACHE.entrySet().iterator();
        while ((imgCacheBytes > MAX_IMG_CACHE_BYTES || IMG_CACHE.size() > 128) && it.hasNext()) {
            Map.Entry<String, CachedImage> eldest = it.next();
            imgCacheBytes -= eldest.getValue().bytes().length;
            it.remove();
        }
    }

    private static boolean isAllowedMangaImageHost(String host) {
        return host.equals("uploads.mangadex.org")
            || host.equals("mangadex.org")
            || host.endsWith(".mangadex.network")
            || host.endsWith(".anilist.co");
    }

    public static String rewriteM3u8(String content, String baseUrl, String referer, String origin) {
        URI base = URI.create(baseUrl);
        String[] lines = content.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder(content.length() + 512);
        boolean nextLineIsStreamPlaylist = false;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                out.append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-STREAM-INF:")) {
                    nextLineIsStreamPlaylist = true;
                }
                if (trimmed.contains("URI=\"")) {
                    boolean subPlaylistAttr = trimmed.startsWith("#EXT-X-MEDIA:");
                    Matcher m = URI_ATTR_PATTERN.matcher(trimmed);
                    StringBuilder sb = new StringBuilder();
                    while (m.find()) {
                        String abs = resolveAbsoluteUrl(base, m.group(1));
                        boolean isPl = subPlaylistAttr || abs.contains(".m3u8");
                        String tok = registerProxyTarget(abs, referer, origin, isPl, false);
                        String proxied = (isPl ? "/api/proxy/m3u8?t=" : "/api/proxy/asset?t=") + tok;
                        m.appendReplacement(sb, Matcher.quoteReplacement("URI=\"" + proxied + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb).append('\n');
                } else {
                    out.append(line).append('\n');
                }
            } else {
                String abs = resolveAbsoluteUrl(base, trimmed);
                boolean isPlaylist = nextLineIsStreamPlaylist || abs.toLowerCase(Locale.ROOT).contains(".m3u8");
                nextLineIsStreamPlaylist = false;
                String tok = registerProxyTarget(abs, referer, origin, isPlaylist, false);
                out.append(isPlaylist ? "/api/proxy/m3u8?t=" : "/api/proxy/asset?t=").append(tok).append('\n');
            }
        }
        return out.toString();
    }

    public static String normalizeVttPositions(String vtt) {
        if (vtt == null || vtt.isEmpty()) return "";
        String[] lines = vtt.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder(vtt.length());
        for (String line : lines) {
            if (line.contains("-->")) {
                String cleaned = line.replaceAll("\\s+(?:line|position|align|vertical):\\S+", "");
                out.append(cleaned).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    public static String resolveAbsoluteUrl(URI base, String ref) {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        if (ref.startsWith("//")) return base.getScheme() + ":" + ref;
        return base.resolve(ref).toString();
    }

    public static String mimeType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".vtt")) return "text/vtt; charset=utf-8";
        return "application/octet-stream";
    }

    public static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static synchronized void trimOldTokens() {
        List<Map.Entry<String, ProxyTarget>> entries = new ArrayList<>(TOKEN_TO_TARGET.entrySet());
        entries.sort(Comparator.comparingLong(e -> e.getValue().createdAt()));
        int toRemove = entries.size() / 2;
        for (int i = 0; i < toRemove; i++) {
            TOKEN_TO_TARGET.remove(entries.get(i).getKey());
        }
        KEY_TO_TOKEN.values().removeIf(tok -> !TOKEN_TO_TARGET.containsKey(tok));
    }

    private static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest, 15));
        } catch (Exception e) {
            return UUID.randomUUID().toString().replace("-", "");
        }
    }
}
