package app.psi.reader;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads anime episodes (HLS playlists + segments + VTT subtitles, or direct MP4)
 * to data/downloads/<id>/ for offline playback in the browser.
 */
public final class DownloadManager {
    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern STREAM_INF_RES = Pattern.compile("RESOLUTION=\\d+x(\\d+)");
    private static final Pattern EXT_X_AUDIO_URI = Pattern.compile("^#EXT-X-MEDIA:.*TYPE=AUDIO.*URI=\"([^\"]+)\"");

    private final Path downloadsRoot;
    private final Path indexFile;
    private final Map<String, Map<String, Object>> jobs = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public DownloadManager(Path projectRoot) throws IOException {
        this.downloadsRoot = projectRoot.resolve("data").resolve("downloads");
        Files.createDirectories(downloadsRoot);
        this.indexFile = downloadsRoot.resolve("index.json");
        loadIndex();
    }

    private synchronized void loadIndex() {
        if (!Files.exists(indexFile)) return;
        try {
            List<Object> arr = Json.asList(Json.parse(HttpSupport.readUtf8(indexFile)));
            for (Object obj : arr) {
                Map<String, Object> item = new LinkedHashMap<>(Json.asMap(obj));
                String id = Json.str(item, "id");
                if (!id.isEmpty()) {
                    if ("downloading".equals(Json.str(item, "status"))) {
                        item.put("status", "failed");
                        item.put("error", "Interrupted before completion");
                    }
                    jobs.put(id, item);
                }
            }
        } catch (Exception ignored) {}
    }

    private synchronized void persistIndex() {
        try {
            List<Map<String, Object>> list = listDownloads();
            HttpSupport.writeUtf8(indexFile, Json.stringify(list));
        } catch (IOException ignored) {}
    }

    public List<Map<String, Object>> listDownloads() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> j : jobs.values()) {
            list.add(new LinkedHashMap<>(j));
        }
        list.sort((a, b) -> Long.compare(
            ((Number) b.getOrDefault("createdAt", 0L)).longValue(),
            ((Number) a.getOrDefault("createdAt", 0L)).longValue()
        ));
        return list;
    }

    public Map<String, Object> startDownload(Map<String, Object> req) {
        String miruroId = Json.str(req, "miruroId");
        String anilistId = Json.str(req, "anilistId");
        String title = Json.str(req, "title");
        String episode = Json.str(req, "episode");
        String mode = Json.str(req, "mode");
        String quality = Json.str(req, "quality");
        String coverUrl = Json.str(req, "coverUrl");
        String directUrl = Json.str(req, "directUrl");
        String format = Json.str(req, "format");
        String referer = Json.str(req, "referer");
        String origin = Json.str(req, "origin");
        String subUrl = Json.str(req, "subUrl");

        if (directUrl.isEmpty() || title.isEmpty()) {
            throw new IllegalArgumentException("Missing stream directUrl or title");
        }

        String id = sanitizeId(title + "_ep" + episode + "_" + mode);
        Map<String, Object> existing = jobs.get(id);
        if (existing != null && "downloading".equals(Json.str(existing, "status"))) {
            return existing;
        }

        Map<String, Object> job = new ConcurrentHashMap<>();
        job.put("id", id);
        job.put("miruroId", miruroId);
        job.put("anilistId", anilistId);
        job.put("title", title);
        job.put("episode", episode);
        job.put("mode", mode.isEmpty() ? "sub" : mode);
        job.put("quality", quality.isEmpty() ? "best" : quality);
        job.put("coverUrl", coverUrl);
        job.put("format", format.isEmpty() ? "hls" : format);
        job.put("status", "downloading");
        job.put("percent", 0);
        job.put("doneSegments", 0);
        job.put("totalSegments", 0);
        job.put("bytes", 0L);
        job.put("createdAt", System.currentTimeMillis());
        job.put("localUrl", "");
        job.put("localSubUrl", "");
        job.put("error", "");

        jobs.put(id, job);
        persistIndex();

        executor.submit(() -> runDownloadJob(id, job, directUrl, format, referer, origin, subUrl, Json.str(req, "mode")));
        return new LinkedHashMap<>(job);
    }

    private void runDownloadJob(
            String id,
            Map<String, Object> job,
            String directUrl,
            String format,
            String referer,
            String origin,
            String subUrl,
            String mode
    ) {
        Path dir = downloadsRoot.resolve(id);
        try {
            Files.createDirectories(dir);

            if (!subUrl.isEmpty()) {
                try {
                    String rawVtt = new String(fetchBytes(subUrl, referer, origin), StandardCharsets.UTF_8);
                    HttpSupport.writeUtf8(dir.resolve("sub.vtt"), HttpSupport.normalizeVttPositions(rawVtt));
                    job.put("localSubUrl", "/api/downloads/file/" + id + "/sub.vtt");
                } catch (Exception ignored) {}
            }

            boolean isHls = "hls".equalsIgnoreCase(format) || directUrl.contains(".m3u8");
            if (!isHls) {
                job.put("totalSegments", 1);
                byte[] mp4 = fetchBytes(directUrl, referer, origin);
                Files.write(dir.resolve("video.mp4"), mp4);
                job.put("doneSegments", 1);
                job.put("bytes", (long) mp4.length);
                job.put("percent", 100);
                job.put("format", "mp4");
                job.put("localUrl", "/api/downloads/file/" + id + "/video.mp4");
                job.put("status", "completed");
                persistIndex();
                return;
            }

            // If master playlist, resolve highest-resolution video variant AND any separate AUDIO track
            String mediaPlaylistUrl = directUrl;
            String rawPlaylist = HttpSupport.httpGetText(mediaPlaylistUrl, HttpSupport.BROWSER_UA, referer, origin, Duration.ofSeconds(15));
            String audioPlaylistUrl = "";
            String bestVariantHeader = "";
            if (rawPlaylist.contains("#EXT-X-STREAM-INF:")) {
                audioPlaylistUrl = pickPreferredAudioUrl(rawPlaylist, mediaPlaylistUrl, mode);
                String picked = pickBestVariantUrl(rawPlaylist, mediaPlaylistUrl);
                if (!picked.isEmpty()) {
                    mediaPlaylistUrl = picked;
                    rawPlaylist = HttpSupport.httpGetText(mediaPlaylistUrl, HttpSupport.BROWSER_UA, referer, origin, Duration.ofSeconds(15));
                }
            }

            List<DownloadTask> tasks = new ArrayList<>();
            String localVideoPl = collectMediaTasks(rawPlaylist, mediaPlaylistUrl, dir, "seg_", "vasset_", tasks);
            String localAudioPl = "";
            if (!audioPlaylistUrl.isEmpty()) {
                String audioRaw = HttpSupport.httpGetText(audioPlaylistUrl, HttpSupport.BROWSER_UA, referer, origin, Duration.ofSeconds(15));
                localAudioPl = collectMediaTasks(audioRaw, audioPlaylistUrl, dir, "aseg_", "aasset_", tasks);
            }

            if (tasks.isEmpty()) {
                throw new IOException("No media segments found in HLS playlist");
            }

            job.put("totalSegments", tasks.size());
            AtomicInteger done = new AtomicInteger(0);
            AtomicLong totalBytes = new AtomicLong(0);
            Semaphore sem = new Semaphore(6);
            List<Future<?>> futures = new ArrayList<>(tasks.size());

            for (DownloadTask t : tasks) {
                futures.add(executor.submit(() -> {
                    sem.acquire();
                    try {
                        byte[] data = fetchBytesWithRetry(t.url(), referer, origin, 2);
                        Files.write(t.dest(), data);
                        long b = totalBytes.addAndGet(data.length);
                        int d = done.incrementAndGet();
                        job.put("doneSegments", d);
                        job.put("bytes", b);
                        job.put("percent", Math.min(99, (d * 100) / tasks.size()));
                    } finally {
                        sem.release();
                    }
                    return null;
                }));
            }

            try {
                for (Future<?> f : futures) {
                    f.get();
                }
            } catch (Exception segErr) {
                for (Future<?> f : futures) f.cancel(true);
                throw segErr;
            }

            if (!localAudioPl.isEmpty()) {
                HttpSupport.writeUtf8(dir.resolve("video.m3u8"), localVideoPl);
                HttpSupport.writeUtf8(dir.resolve("audio.m3u8"), localAudioPl);
                String masterOut = "#EXTM3U\n"
                    + "#EXT-X-VERSION:4\n"
                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n"
                    + "#EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO=\"audio\"\n"
                    + "video.m3u8\n";
                HttpSupport.writeUtf8(dir.resolve("playlist.m3u8"), masterOut);
            } else {
                HttpSupport.writeUtf8(dir.resolve("playlist.m3u8"), localVideoPl);
            }
            job.put("format", "hls");
            job.put("localUrl", "/api/downloads/file/" + id + "/playlist.m3u8");
            job.put("percent", 100);
            job.put("status", "completed");
            persistIndex();
        } catch (Exception e) {
            job.put("status", "failed");
            job.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
            persistIndex();
        }
    }

    private static String collectMediaTasks(
            String rawPlaylist,
            String baseUrl,
            Path dir,
            String segPrefix,
            String assetPrefix,
            List<DownloadTask> tasks
    ) {
        URI base = URI.create(baseUrl);
        String[] lines = rawPlaylist.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder(rawPlaylist.length());
        int segIdx = 0;
        int assetIdx = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                out.append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"")) {
                    Matcher m = URI_ATTR.matcher(trimmed);
                    StringBuilder sb = new StringBuilder();
                    while (m.find()) {
                        String abs = HttpSupport.resolveAbsoluteUrl(base, m.group(1));
                        String localName = assetPrefix + (assetIdx++) + ".bin";
                        tasks.add(new DownloadTask(abs, dir.resolve(localName)));
                        m.appendReplacement(sb, Matcher.quoteReplacement("URI=\"" + localName + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb).append('\n');
                } else {
                    out.append(line).append('\n');
                }
            } else {
                String abs = HttpSupport.resolveAbsoluteUrl(base, trimmed);
                String localName = String.format("%s%05d.ts", segPrefix, segIdx++);
                tasks.add(new DownloadTask(abs, dir.resolve(localName)));
                out.append(localName).append('\n');
            }
        }
        return out.toString();
    }

    private static String pickPreferredAudioUrl(String master, String masterUrl, String mode) {
        URI base = URI.create(masterUrl);
        String fallback = "";
        boolean wantDub = "dub".equalsIgnoreCase(mode);
        for (String line : master.replace("\r\n", "\n").split("\n")) {
            String l = line.trim();
            Matcher m = EXT_X_AUDIO_URI.matcher(l);
            if (!m.find()) continue;
            String abs = HttpSupport.resolveAbsoluteUrl(base, m.group(1));
            if (fallback.isEmpty()) fallback = abs;
            String lower = l.toLowerCase(Locale.ROOT);
            if (wantDub && (lower.contains("eng") || lower.contains("english"))) return abs;
            if (!wantDub && (lower.contains("jpn") || lower.contains("japanese") || lower.contains("default=yes"))) return abs;
        }
        return fallback;
    }

    public boolean deleteDownload(String id) throws IOException {
        String clean = sanitizeId(id);
        Map<String, Object> removed = jobs.remove(clean);
        Path dir = downloadsRoot.resolve(clean);
        if (Files.isDirectory(dir)) {
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
        persistIndex();
        return removed != null;
    }

    public void handleFileRequest(MiniHttpServer.HttpContext ctx, String subPath) throws IOException {
        // subPath format: <id>/<filename>
        int slash = subPath.indexOf('/');
        if (slash <= 0 || slash >= subPath.length() - 1) {
            HttpSupport.sendJson(ctx, 404, Map.of("error", "Invalid download path"));
            return;
        }
        String id = subPath.substring(0, slash);
        String file = subPath.substring(slash + 1);
        Path target = downloadsRoot.resolve(id).resolve(file).normalize();
        if (!target.startsWith(downloadsRoot) || !Files.isRegularFile(target)) {
            HttpSupport.sendJson(ctx, 404, Map.of("error", "Downloaded file not found"));
            return;
        }
        String ct = file.endsWith(".m3u8")
            ? "application/vnd.apple.mpegurl; charset=utf-8"
            : (file.endsWith(".ts") ? "video/mp2t" : HttpSupport.mimeType(file));
        HttpSupport.addCors(ctx);
        ctx.setHeader("Cache-Control", "no-store");
        ctx.setHeader("Accept-Ranges", "bytes");
        ctx.setHeader("Content-Type", ct);

        long totalLen = Files.size(target);
        String rangeHeader = ctx.header("range");
        long start = 0L;
        long end = totalLen - 1L;
        boolean isPartial = false;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma);
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    if (!sPart.isEmpty()) {
                        start = Math.max(0L, Long.parseLong(sPart));
                        end = ePart.isEmpty() ? (totalLen - 1L) : Math.min(totalLen - 1L, Long.parseLong(ePart));
                    } else if (!ePart.isEmpty()) {
                        long suffix = Long.parseLong(ePart);
                        start = Math.max(0L, totalLen - suffix);
                        end = totalLen - 1L;
                    }
                    if (start <= end && start < totalLen) {
                        isPartial = true;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }

        if (isPartial) {
            long contentLen = (end - start) + 1L;
            ctx.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
            try (RandomAccessFile raf = new RandomAccessFile(target.toFile(), "r")) {
                raf.seek(start);
                InputStream bounded = new InputStream() {
                    long remaining = contentLen;
                    @Override public int read() throws IOException {
                        if (remaining <= 0) return -1;
                        int b = raf.read();
                        if (b >= 0) remaining--;
                        return b;
                    }
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        if (remaining <= 0) return -1;
                        int n = raf.read(b, off, (int) Math.min(len, remaining));
                        if (n > 0) remaining -= n;
                        return n;
                    }
                };
                ctx.sendStream(206, contentLen, bounded);
            }
            return;
        }

        try (InputStream in = new BufferedInputStream(Files.newInputStream(target), 32768)) {
            ctx.sendStream(200, totalLen, in);
        }
    }

    private static String pickBestVariantUrl(String master, String masterUrl) {
        URI base = URI.create(masterUrl);
        String[] lines = master.replace("\r\n", "\n").split("\n");
        int bestH = -1;
        String bestUrl = "";
        for (int i = 0; i < lines.length - 1; i++) {
            String l = lines[i].trim();
            if (l.startsWith("#EXT-X-STREAM-INF:")) {
                String next = lines[i + 1].trim();
                if (next.isEmpty() || next.startsWith("#")) continue;
                int h = 0;
                Matcher m = STREAM_INF_RES.matcher(l);
                if (m.find()) h = Integer.parseInt(m.group(1));
                if (h > bestH) {
                    bestH = h;
                    bestUrl = HttpSupport.resolveAbsoluteUrl(base, next);
                }
            }
        }
        return bestUrl;
    }

    private static byte[] fetchBytesWithRetry(String url, String referer, String origin, int retries)
            throws IOException, InterruptedException {
        IOException last = null;
        for (int i = 0; i <= retries; i++) {
            try {
                return fetchBytes(url, referer, origin);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    private static byte[] fetchBytes(String url, String referer, String origin) throws IOException {
        return HttpSupport.httpGetBytes(url, HttpSupport.BROWSER_UA, referer, origin, Duration.ofSeconds(25));
    }

    private static String sanitizeId(String raw) {
        return raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_").replaceAll("^_+|_+$", "");
    }

    private record DownloadTask(String url, Path dest) {}
}
