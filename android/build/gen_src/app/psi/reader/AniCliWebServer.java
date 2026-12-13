package app.psi.reader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;

/**
 * Main HTTP server uniting the ani-cli anime bridge, AniList metadata,
 * MangaDex Manga/Manhwa reader APIs, HLS/image proxies, and static frontend.
 */
public final class AniCliWebServer {
    private final Path projectRoot;
    private final Path publicDir;
    private volatile AssetProvider assets;
    private final Map<String, byte[]> staticCache = new ConcurrentHashMap<>();
    private final Map<String, Object[]> suggestCache = new ConcurrentHashMap<>();
    private final Map<String, Object[]> adaptCache = new ConcurrentHashMap<>();
    private final Map<String, Object[]> animeDetailCache = new ConcurrentHashMap<>();
    private final ExecutorService bgExec = Executors.newCachedThreadPool();
    private final AniCliEngine aniCli;
    private final AniListClient aniList;
    private final MangaDexClient mangaDex;
    private final AtsuClient atsu;
    private final WeebCentralClient weebCentral;
    private final MangaPillClient mangaPill;
    private final LibraryStore store;
    private final TrackerClient trackers;
    private final DownloadManager downloads;
    private final Map<String, String> lastTrackerPush = new ConcurrentHashMap<>();
    private volatile Map<String, Object> cachedHomeData;
    private volatile long homeCacheExpiresAt = 0L;

    public AniCliWebServer(Path projectRoot) throws IOException {
        this.projectRoot = projectRoot;
        this.publicDir = projectRoot.resolve("public").normalize();
        this.aniCli = new AniCliEngine(projectRoot);
        this.aniList = new AniListClient();
        this.mangaDex = new MangaDexClient();
        this.atsu = new AtsuClient();
        this.weebCentral = new WeebCentralClient();
        this.mangaPill = new MangaPillClient();
        this.store = new LibraryStore(projectRoot);
        this.trackers = new TrackerClient(projectRoot);
        this.downloads = new DownloadManager(projectRoot);
    }

    public static void main(String[] args) throws Exception {
        int port = 4862;
        String envPort = System.getenv("PORT");
        if (envPort != null && !envPort.isBlank()) {
            port = Integer.parseInt(envPort.trim());
        } else if (args.length > 0) {
            port = Integer.parseInt(args[0].trim());
        }

        Path root = Paths.get("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("public")) && Files.isDirectory(root.getParent().resolve("public"))) {
            root = root.getParent();
        }
        MiniHttpServer server = startServer(root, port, null);
        System.out.println("PSI_WEB_READY http://127.0.0.1:" + server.getPort());
    }

    public void setAssetProvider(AssetProvider assets) {
        this.assets = assets;
        this.staticCache.clear();
    }

    public static MiniHttpServer startServer(Path projectRoot, int port, AssetProvider assets) throws IOException {
        try { System.setProperty("http.maxConnections", "32"); } catch (Exception ignored) {}
        AniCliWebServer app = new AniCliWebServer(projectRoot);
        if (assets != null) app.setAssetProvider(assets);
        MiniHttpServer server = new MiniHttpServer("127.0.0.1", port, app::handleApi, app::handleStatic);
        server.start();
        return server;
    }

    private void handleApi(MiniHttpServer.HttpContext ex) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(ex.method())) {
            HttpSupport.addCors(ex);
            ex.sendEmpty(204);
            return;
        }
        String path = ex.path();
        Map<String, String> q = HttpSupport.parseQuery(ex.rawQuery());
        try {
            switch (path) {
                case "/api/system/status" -> {
                    Map<String, Object> cfg = store.loadConfig();
                    Map<String, Object> env = aniCli.detectEnvironment(cfg);
                    env.put("config", cfg);
                    env.put("aniHsts", store.readAniHsts());
                    HttpSupport.sendJson(ex, 200, env);
                }
                case "/api/system/config" -> {
                    if (!"POST".equalsIgnoreCase(ex.method())) {
                        HttpSupport.sendJson(ex, 405, Map.of("error", "POST required"));
                        return;
                    }
                    Map<String, Object> incoming = Json.asMap(Json.parse(ex.bodyString()));
                    Map<String, Object> saved = store.saveConfig(incoming);
                    Map<String, Object> env = aniCli.detectEnvironment(saved);
                    env.put("config", saved);
                    HttpSupport.sendJson(ex, 200, env);
                }
                case "/api/home" -> handleHome(ex);
                case "/api/search/suggest" -> HttpSupport.sendJson(ex, 200, handleSearchSuggest(q));
                case "/api/anime/trending" -> {
                    int page = parseInt(q.get("page"), 1);
                    String sort = q.getOrDefault("sort", "TRENDING_DESC");
                    List<Map<String, Object>> items;
                    try { items = aniList.trending("ANIME", sort, page, 24, ""); }
                    catch (Exception e) { items = fetchJikanTrendingAnime(); }
                    HttpSupport.sendJson(ex, 200, Map.of("items", items));
                }
                case "/api/anime/search" -> {
                    String query = q.getOrDefault("q", "").trim();
                    if (query.isEmpty()) {
                        HttpSupport.sendJson(ex, 200, Map.of("items", List.of()));
                        return;
                    }
                    HttpSupport.sendJson(ex, 200, Map.of("items", aniCli.search(query)));
                }
                case "/api/anime/detail" -> handleAnimeDetail(ex, q);
                case "/api/anime/episodes" -> {
                    String miruroId = q.getOrDefault("id", "").trim();
                    if (miruroId.isEmpty()) {
                        HttpSupport.sendJson(ex, 400, Map.of("error", "Missing miruro id"));
                        return;
                    }
                    HttpSupport.sendJson(ex, 200, aniCli.episodes(miruroId));
                }
                case "/api/anime/stream" -> handleAnimeStream(ex, q);
                case "/api/anime/nextep" -> {
                    String query = q.getOrDefault("q", "").trim();
                    List<Map<String, Object>> items = query.isEmpty()
                        ? aniList.upcomingCountdowns(24)
                        : aniList.searchSchedule(query);
                    HttpSupport.sendJson(ex, 200, Map.of("items", items));
                }
                case "/api/schedule/week" -> {
                    long nowSec = System.currentTimeMillis() / 1000L;
                    long start = parseLong(q.get("start"), nowSec - 7L * 86400L);
                    long end = parseLong(q.get("end"), start + 8L * 86400L);
                    List<Map<String, Object>> items = aniList.weeklySchedule(start, end);
                    HttpSupport.sendJson(ex, 200, Map.of("start", start, "end", end, "items", items));
                }
                case "/api/anime/launch-external" -> {
                    if (!"POST".equalsIgnoreCase(ex.method())) {
                        HttpSupport.sendJson(ex, 405, Map.of("error", "POST required"));
                        return;
                    }
                    Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
                    HttpSupport.sendJson(ex, 200, aniCli.launchExternalPlayer(body, store.loadConfig()));
                }
                case "/api/proxy/m3u8" -> HttpSupport.handleProxyM3u8(ex);
                case "/api/proxy/asset" -> HttpSupport.handleProxyAsset(ex);
                case "/api/manga/browse" -> {
                    String source = q.getOrDefault("source", "atsu").toLowerCase(Locale.ROOT);
                    String type = q.getOrDefault("type", "all");
                    String query = q.getOrDefault("q", "");
                    String sort = q.getOrDefault("sort", "followedCount");
                    int page = parseInt(q.get("page"), 1);
                    int limit = parseInt(q.get("limit"), 24);
                    Map<String, Object> result = switch (source) {
                        case "weebcentral" -> weebCentral.browse(type, query, sort, page, limit);
                        case "mangapill" -> mangaPill.browse(type, query, page);
                        case "mangadex" -> mangaDex.browse(type, query, sort, page, limit);
                        default -> atsu.browse(type, query, sort, page, limit);
                    };
                    HttpSupport.sendJson(ex, 200, result);
                }
                case "/api/manga/detail" -> {
                    String id = q.getOrDefault("id", "").trim();
                    if (id.isEmpty()) {
                        HttpSupport.sendJson(ex, 400, Map.of("error", "Missing manga id"));
                        return;
                    }
                    Map<String, Object> detail = id.startsWith("at:")
                        ? new LinkedHashMap<>(atsu.detail(id))
                        : (id.startsWith("wc:")
                            ? new LinkedHashMap<>(weebCentral.detail(id))
                            : (id.startsWith("mp:")
                                ? new LinkedHashMap<>(mangaPill.detail(id))
                                : new LinkedHashMap<>(mangaDex.detail(id))));

                    int alId = parseInt(Json.str(detail, "anilistId"), 0);
                    String adaptKey = alId > 0 ? ("id:" + alId) : ("title:" + Json.str(detail, "title").toLowerCase(Locale.ROOT).trim());
                    Object[] cachedAdapt = !adaptKey.endsWith(":") ? adaptCache.get(adaptKey) : null;
                    if (cachedAdapt != null && System.currentTimeMillis() < (Long) cachedAdapt[0]) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> prevAdapt = (Map<String, Object>) cachedAdapt[1];
                        if (!prevAdapt.isEmpty()) detail.put("animeAdaptation", prevAdapt);
                    } else if (!adaptKey.endsWith(":")) {
                        Future<Map<String, Object>> adaptFut = null;
                        if (alId > 0) {
                            final int fAlId = alId;
                            adaptFut = bgExec.submit(() -> {
                                try { return findBestAnimeAdaptation(aniList.detail(fAlId)); }
                                catch (Exception e) { return null; }
                            });
                        } else if (!id.startsWith("wc:") || Boolean.TRUE.equals(detail.get("hasAnimeFlag"))) {
                            final String dTitle = Json.str(detail, "title");
                            adaptFut = bgExec.submit(() -> {
                                try { return findBestAnimeAdaptation(aniList.findAnimeAdaptationByTitle(dTitle)); }
                                catch (Exception e) { return null; }
                            });
                        }
                        if (adaptFut != null) {
                            try {
                                Map<String, Object> adapt = adaptFut.get(2800, TimeUnit.MILLISECONDS);
                                adaptCache.put(adaptKey, new Object[]{
                                    System.currentTimeMillis() + 10 * 60 * 1000L,
                                    adapt != null ? adapt : Map.of()
                                });
                                if (adapt != null) detail.put("animeAdaptation", adapt);
                            } catch (TimeoutException te) {
                                adaptFut.cancel(true);
                            } catch (Exception ignored) {
                                adaptFut.cancel(true);
                                adaptCache.put(adaptKey, new Object[]{ System.currentTimeMillis() + 2 * 60 * 1000L, Map.of() });
                            }
                        }
                    }
                    HttpSupport.sendJson(ex, 200, detail);
                }
                case "/api/manga/chapters" -> {
                    String id = q.getOrDefault("id", "").trim();
                    if (id.isEmpty()) {
                        HttpSupport.sendJson(ex, 400, Map.of("error", "Missing manga id"));
                        return;
                    }
                    String lang = q.getOrDefault("lang", "en");
                    String order = q.getOrDefault("order", "asc");
                    int offset = parseInt(q.get("offset"), 0);
                    int limit = parseInt(q.get("limit"), 250);
                    Map<String, Object> ch = id.startsWith("at:")
                        ? atsu.chapters(id, order)
                        : (id.startsWith("wc:")
                            ? weebCentral.chapters(id, order)
                            : (id.startsWith("mp:")
                                ? mangaPill.chapters(id, order)
                                : mangaDex.chapters(id, lang, order, offset, limit)));
                    HttpSupport.sendJson(ex, 200, ch);
                }
                case "/api/manga/pages" -> {
                    String chId = q.getOrDefault("chapterId", "").trim();
                    if (chId.isEmpty()) {
                        HttpSupport.sendJson(ex, 400, Map.of("error", "Missing chapterId"));
                        return;
                    }
                    boolean saver = "true".equalsIgnoreCase(q.get("saver")) || "1".equals(q.get("saver"));
                    Map<String, Object> pages = chId.startsWith("at:")
                        ? atsu.pages(chId)
                        : (chId.startsWith("wc:")
                            ? weebCentral.pages(chId)
                            : (chId.startsWith("mp:")
                                ? mangaPill.pages(chId)
                                : mangaDex.pages(chId, saver)));
                    HttpSupport.sendJson(ex, 200, pages);
                }
                case "/api/manga/image" -> HttpSupport.handleMangaImageProxy(ex);
                case "/api/library" -> handleLibrary(ex);
                case "/api/library/export" -> handleLibraryExport(ex, q);
                case "/api/library/import" -> handleLibraryImport(ex);
                case "/api/library/progress" -> {
                    Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
                    Map<String, Object> lib = store.recordProgress(body);
                    HttpSupport.sendJson(ex, 200, lib);
                    String key = Json.str(body, "key");
                    Map<String, Object> trackedMap = Json.asMap(lib.get("trackedItems"));
                    Map<String, Object> tr = Json.asMap(trackedMap.get(key));
                    if (!tr.isEmpty()) {
                        String sig = Json.str(tr, "status") + "|" + Json.numInt(tr.get("progress"), 0);
                        if (!sig.equals(lastTrackerPush.get(key))) {
                            lastTrackerPush.put(key, sig);
                            bgExec.submit(() -> trackers.pushAsyncToConnectedTrackers(aniList, tr));
                        }
                    }
                }
                case "/api/library/track" -> {
                    Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
                    Map<String, Object> lib = store.upsertTracked(body);
                    HttpSupport.sendJson(ex, 200, lib);
                    String key = Json.str(body, "key");
                    Map<String, Object> tr = Json.asMap(Json.asMap(lib.get("trackedItems")).get(key));
                    if (!tr.isEmpty()) {
                        bgExec.submit(() -> trackers.pushAsyncToConnectedTrackers(aniList, tr));
                    }
                }
                case "/api/trackers/status" -> HttpSupport.sendJson(ex, 200, trackers.getPublicStatus());
                case "/api/trackers/connect" -> handleTrackerConnect(ex);
                case "/api/trackers/disconnect" -> {
                    Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
                    HttpSupport.sendJson(ex, 200, trackers.disconnect(Json.str(body, "service")));
                }
                case "/api/trackers/sync" -> handleTrackerSync(ex);
                case "/api/trackers/mal/callback" -> handleMalOAuthCallback(ex, q);
                case "/api/library/bookmark" -> {
                    Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
                    HttpSupport.sendJson(ex, 200, store.toggleBookmark(body));
                }
                case "/api/library/remove" -> {
                    Map<String, Object> body = ex.bodyString().isBlank() ? Map.of() : Json.asMap(Json.parse(ex.bodyString()));
                    String key = !Json.str(body, "key").isEmpty() ? Json.str(body, "key") : q.getOrDefault("key", "");
                    String list = !Json.str(body, "list").isEmpty() ? Json.str(body, "list") : q.getOrDefault("list", "all");
                    HttpSupport.sendJson(ex, 200, store.removeItem(key, list));
                }
                case "/api/downloads" -> HttpSupport.sendJson(ex, 200, Map.of("items", downloads.listDownloads()));
                case "/api/downloads/start" -> {
                    if (!"POST".equalsIgnoreCase(ex.method())) {
                        HttpSupport.sendJson(ex, 405, Map.of("error", "POST required"));
                        return;
                    }
                    Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
                    HttpSupport.sendJson(ex, 200, downloads.startDownload(body));
                }
                case "/api/downloads/delete" -> {
                    String id = q.getOrDefault("id", "").trim();
                    HttpSupport.sendJson(ex, 200, Map.of("deleted", downloads.deleteDownload(id)));
                }
                default -> {
                    if (path.startsWith("/api/downloads/file/")) {
                        downloads.handleFileRequest(ex, path.substring("/api/downloads/file/".length()));
                    } else {
                        HttpSupport.sendJson(ex, 404, Map.of("error", "Unknown API route: " + path));
                    }
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            HttpSupport.sendJson(ex, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            HttpSupport.sendJson(ex, 502, Map.of("error", e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    private void handleHome(MiniHttpServer.HttpContext ex) throws Exception {
        Map<String, String> q = HttpSupport.parseQuery(ex.rawQuery());
        boolean forceRefresh = "1".equals(q.get("refresh"));
        long now = System.currentTimeMillis();
        Map<String, Object> base = forceRefresh ? null : cachedHomeData;

        // On APK and Desktop cold start, return saved disk cache immediately and refresh in background
        if (base == null && !forceRefresh) {
            Map<String, Object> disk = readHomeDiskCache();
            if (!Json.asList(disk.get("trendingAnime")).isEmpty() || !Json.asList(disk.get("topManhwa")).isEmpty()) {
                bgExec.submit(() -> {
                    try { buildFreshHomeData(); } catch (Exception ignored) {}
                });
                Map<String, Object> out = new LinkedHashMap<>(disk);
                out.remove("proxyTargets");
                out.put("stale", true);
                out.put("offline", false);
                out.put("library", store.loadLibrary());
                HttpSupport.sendJson(ex, 200, out);
                return;
            }
        }

        if (base == null || now > homeCacheExpiresAt) {
            base = buildFreshHomeData();
        }

        Map<String, Object> out = new LinkedHashMap<>(base);
        out.put("library", store.loadLibrary());
        HttpSupport.sendJson(ex, 200, out);
    }

    private Map<String, Object> buildFreshHomeData() {
        long now = System.currentTimeMillis();
        var animeFuture = bgExec.submit(() -> {
            try { return aniList.trending("ANIME", "TRENDING_DESC", 1, 14, ""); }
            catch (Exception e) { return fetchJikanTrendingAnime(); }
        });
        var manhwaFuture = bgExec.submit(() -> {
            try { return atsu.browse("manhwa", "", "followedCount", 1, 12); }
            catch (Exception e) {
                try { return weebCentral.browse("manhwa", "", "followedCount", 1, 12); }
                catch (Exception e2) { return Map.<String, Object>of("items", List.of(), "failed", true); }
            }
        });
        var mangaFuture = bgExec.submit(() -> {
            try { return atsu.browse("manga", "", "followedCount", 1, 12); }
            catch (Exception e) {
                try { return weebCentral.browse("manga", "", "followedCount", 1, 12); }
                catch (Exception e2) { return Map.<String, Object>of("items", List.of(), "failed", true); }
            }
        });
        var scheduleFuture = bgExec.submit(() -> {
            try { return aniList.upcomingCountdowns(12); }
            catch (Exception e) { return List.<Map<String, Object>>of(); }
        });

        List<Object> animeList = List.of();
        List<Object> manhwaList = List.of();
        List<Object> mangaList = List.of();
        List<Map<String, Object>> schedList = List.of();
        boolean anyLiveOk = false;

        try {
            List<Map<String, Object>> gotAnime = animeFuture.get(7, TimeUnit.SECONDS);
            if (gotAnime != null && !gotAnime.isEmpty()) {
                animeList = new ArrayList<>(gotAnime);
                anyLiveOk = true;
            }
        } catch (Exception ignored) {}

        try {
            Map<String, Object> mw = manhwaFuture.get(7, TimeUnit.SECONDS);
            List<Object> gotMw = Json.asList(mw.get("items"));
            if (!gotMw.isEmpty()) {
                manhwaList = gotMw;
                anyLiveOk = true;
            }
        } catch (Exception ignored) {}

        try {
            Map<String, Object> mg = mangaFuture.get(7, TimeUnit.SECONDS);
            List<Object> gotMg = Json.asList(mg.get("items"));
            if (!gotMg.isEmpty()) {
                mangaList = gotMg;
                anyLiveOk = true;
            }
        } catch (Exception ignored) {}

        try {
            schedList = scheduleFuture.get(2200, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {}

        Map<String, Object> diskCache = readHomeDiskCache();
        if (animeList.isEmpty()) animeList = Json.asList(diskCache.get("trendingAnime"));
        if (manhwaList.isEmpty()) manhwaList = Json.asList(diskCache.get("topManhwa"));
        if (mangaList.isEmpty()) mangaList = Json.asList(diskCache.get("topManga"));
        if (schedList.isEmpty()) {
            List<Map<String, Object>> cachedSched = new ArrayList<>();
            for (Object sObj : Json.asList(diskCache.get("schedule"))) {
                cachedSched.add(Json.asMap(sObj));
            }
            schedList = cachedSched;
        }

        Map<String, Object> fresh = new LinkedHashMap<>();
        fresh.put("trendingAnime", animeList);
        fresh.put("topManhwa", manhwaList);
        fresh.put("topManga", mangaList);
        fresh.put("schedule", schedList);
        fresh.put("offline", !anyLiveOk);

        if (anyLiveOk) {
            writeHomeDiskCache(fresh);
            cachedHomeData = fresh;
            homeCacheExpiresAt = now + 2 * 60 * 1000L;
        } else {
            homeCacheExpiresAt = 0L;
        }
        return fresh;
    }

    private List<Map<String, Object>> fetchJikanTrendingAnime() {
        try {
            String raw = HttpSupport.httpGetText(
                "https://api.jikan.moe/v4/top/anime?filter=airing&limit=14",
                HttpSupport.APP_UA, null, null, java.time.Duration.ofSeconds(10)
            );
            Map<String, Object> root = Json.asMap(Json.parse(raw));
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object itemObj : Json.asList(root.get("data"))) {
                Map<String, Object> a = Json.asMap(itemObj);
                String title = !Json.str(a, "title_english").isEmpty() ? Json.str(a, "title_english") : Json.str(a, "title");
                Map<String, Object> images = Json.asMap(Json.asMap(a.get("images")).get("jpg"));
                String cover = !Json.str(images, "large_image_url").isEmpty()
                    ? Json.str(images, "large_image_url")
                    : Json.str(images, "image_url");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("anilistId", 0);
                m.put("mediaType", "anime");
                m.put("title", title);
                m.put("coverUrl", cover);
                m.put("bannerUrl", cover);
                m.put("format", Json.str(a, "type").isEmpty() ? "TV" : Json.str(a, "type"));
                m.put("status", Json.str(a, "status"));
                m.put("episodeCount", Json.numInt(a.get("episodes"), 0));
                double sc = Json.numDouble(a.get("score"), 0.0);
                m.put("averageScore", sc > 0 ? (int) Math.round(sc * 10.0) : 0);
                m.put("seasonYear", Json.numInt(a.get("year"), 0));
                m.put("description", Json.str(a, "synopsis"));
                out.add(m);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, Object> readHomeDiskCache() {
        try {
            Path f = projectRoot.resolve("data").resolve("home_cache.json");
            if (Files.isRegularFile(f)) {
                Map<String, Object> disk = Json.asMap(Json.parse(HttpSupport.readUtf8(f)));
                for (Object ptObj : Json.asList(disk.get("proxyTargets"))) {
                    Map<String, Object> pt = Json.asMap(ptObj);
                    String directUrl = Json.str(pt, "url");
                    if (!directUrl.isEmpty()) {
                        HttpSupport.registerProxyTarget(
                            directUrl,
                            Json.str(pt, "referer"),
                            Json.str(pt, "origin"),
                            false,
                            false
                        );
                    }
                }
                return disk;
            }
        } catch (Exception ignored) {}
        return Map.of();
    }

    private void writeHomeDiskCache(Map<String, Object> fresh) {
        try {
            Path f = projectRoot.resolve("data").resolve("home_cache.json");
            Map<String, Object> copy = new LinkedHashMap<>(fresh);
            copy.remove("offline");
            List<Map<String, String>> proxyTargets = new ArrayList<>();
            Set<String> seenTokens = new HashSet<>();
            for (String key : List.of("trendingAnime", "topManhwa", "topManga")) {
                for (Object obj : Json.asList(fresh.get(key))) {
                    String cov = Json.str(Json.asMap(obj), "coverUrl");
                    if (cov.startsWith("/api/proxy/asset?t=")) {
                        String tok = cov.substring("/api/proxy/asset?t=".length());
                        int amp = tok.indexOf('&');
                        if (amp >= 0) tok = tok.substring(0, amp);
                        if (seenTokens.add(tok)) {
                            HttpSupport.ProxyTarget pt = HttpSupport.resolveToken(tok);
                            if (pt != null && !pt.url().isBlank()) {
                                Map<String, String> rec = new LinkedHashMap<>();
                                rec.put("url", pt.url());
                                if (!pt.referer().isEmpty()) rec.put("referer", pt.referer());
                                if (!pt.origin().isEmpty()) rec.put("origin", pt.origin());
                                proxyTargets.add(rec);
                            }
                        }
                    }
                }
            }
            copy.put("proxyTargets", proxyTargets);
            HttpSupport.writeUtf8(f, Json.stringify(copy));
        } catch (Exception ignored) {}
    }

    private void handleAnimeDetail(MiniHttpServer.HttpContext ex, Map<String, String> q) throws Exception {
        String miruroId = q.getOrDefault("id", "").trim();
        int alId = parseInt(q.get("anilistId"), 0);
        String title = q.getOrDefault("title", "").trim();
        String cacheKey = miruroId + "|" + alId + "|" + title.toLowerCase(Locale.ROOT);
        Object[] cachedEntry = animeDetailCache.get(cacheKey);
        if (cachedEntry != null && System.currentTimeMillis() <= (Long) cachedEntry[0]) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cachedDetail = (Map<String, Object>) cachedEntry[1];
            String cMiruro = Json.str(cachedDetail, "miruroId");
            if (!cMiruro.isEmpty() && !Json.asList(cachedDetail.get("episodes")).isEmpty()) {
                String cEp = q.getOrDefault("ep", "").trim();
                if (cEp.isEmpty()) cEp = Json.str(Json.asList(cachedDetail.get("episodes")).get(0));
                String cMode = "dub".equalsIgnoreCase(q.getOrDefault("mode", "sub")) && Json.boolVal(cachedDetail.get("hasDub"), false) ? "dub" : "sub";
                final String fcMiruro = cMiruro;
                final String fcEp = cEp.isEmpty() ? "1" : cEp;
                final String fcMode = cMode;
                bgExec.submit(() -> aniCli.prewarmStreams(fcMiruro, fcEp, fcMode));
            }
            HttpSupport.sendJson(ex, 200, cachedDetail);
            return;
        }

        final String initMiruroId = miruroId;
        final String initTitle = title;
        // Run AniList metadata, Miruro search (when miruroId missing), and Miruro episodes (when miruroId known) in parallel
        Future<Map<String, Object>> alFuture = alId > 0 ? bgExec.submit(() -> {
            try { return aniList.detail(alId); } catch (Exception e) { return Map.<String, Object>of(); }
        }) : null;
        Future<List<Map<String, Object>>> searchFuture = (initMiruroId.isEmpty() && !initTitle.isEmpty()) ? bgExec.submit(() -> {
            try { return aniCli.search(initTitle); } catch (Exception e) { return List.<Map<String, Object>>of(); }
        }) : null;
        Future<Map<String, Object>> epsFuture = !initMiruroId.isEmpty() ? bgExec.submit(() -> {
            try { return aniCli.episodes(initMiruroId); } catch (Exception e) { return Map.<String, Object>of(); }
        }) : null;

        Map<String, Object> detail = new LinkedHashMap<>();
        int resolvedAlId = alId;
        String resolvedTitle = title;
        if (alFuture != null) {
            try {
                Map<String, Object> alDetail = alFuture.get();
                if ("MANGA".equalsIgnoreCase(Json.str(alDetail, "aniListType"))) {
                    Map<String, Object> adapt = findBestAnimeAdaptation(alDetail);
                    if (adapt != null) {
                        resolvedAlId = Json.numInt(adapt.get("id"), 0);
                        resolvedTitle = Json.str(adapt, "title");
                        alDetail = resolvedAlId > 0 ? aniList.detail(resolvedAlId) : Map.of();
                        if (searchFuture != null) searchFuture = null;
                    } else {
                        detail.putAll(alDetail);
                        detail.put("miruroId", "");
                        detail.put("episodes", List.of());
                        detail.put("totalEpisodes", 0);
                        detail.put("hasDub", false);
                        detail.put("dubCount", 0);
                        detail.put("noAnimeAdaptation", true);
                        animeDetailCache.put(cacheKey, new Object[]{ System.currentTimeMillis() + 3 * 60_000L, detail });
                        HttpSupport.sendJson(ex, 200, detail);
                        return;
                    }
                }
                detail.putAll(alDetail);
            } catch (Exception ignored) {}
        }

        // Resolve miruroId strictly by AniList ID or exact normalized title (never blind fuzzy hit[0])
        String searchTitle = !Json.str(detail, "title").isEmpty() ? Json.str(detail, "title") : resolvedTitle;
        int searchDubCount = -1;
        if (miruroId.isEmpty() && !searchTitle.isEmpty()) {
            List<Map<String, Object>> hits = (searchFuture != null && searchTitle.equalsIgnoreCase(resolvedTitle))
                ? searchFuture.get()
                : aniCli.search(searchTitle);
            Map<String, Object> best = null;
            for (Map<String, Object> h : hits) {
                if (resolvedAlId > 0 && String.valueOf(resolvedAlId).equals(Json.str(h, "anilistId"))) {
                    best = h;
                    break;
                }
            }
            if (best == null) {
                Set<String> wantedTitles = new HashSet<>();
                addNormalizedTitle(wantedTitles, resolvedTitle);
                addNormalizedTitle(wantedTitles, Json.str(detail, "title"));
                addNormalizedTitle(wantedTitles, Json.str(detail, "romajiTitle"));
                for (Map<String, Object> h : hits) {
                    if (wantedTitles.contains(normalizeTitle(Json.str(h, "title")))
                            || wantedTitles.contains(normalizeTitle(Json.str(h, "romajiTitle")))) {
                        best = h;
                        break;
                    }
                }
            }
            if (best != null) {
                miruroId = Json.str(best, "miruroId");
                searchDubCount = Json.numInt(best.get("dubCount"), -1);
                if (detail.isEmpty()) detail.putAll(best);
                detail.put("searchIndex", best.get("searchIndex"));
            }
        }
        if (!miruroId.isEmpty()) {
            detail.put("miruroId", miruroId);
            Map<String, Object> eps = epsFuture != null ? epsFuture.get() : aniCli.episodes(miruroId);
            detail.put("episodes", eps.getOrDefault("episodes", List.of()));
            detail.put("totalEpisodes", eps.getOrDefault("totalEpisodes", 0));
            boolean epsHasDub = Json.boolVal(eps.get("hasDub"), false);
            int dubCount = Json.numInt(eps.get("dubCount"), 0);
            if (searchDubCount >= 0 && dubCount == 0) dubCount = searchDubCount;
            detail.put("dubCount", dubCount);
            boolean hasDub = epsHasDub || dubCount > 0;
            detail.put("hasDub", hasDub);
            List<Object> epObjs = Json.asList(detail.get("episodes"));
            if (!epObjs.isEmpty()) {
                String warmEp = q.getOrDefault("ep", "").trim();
                if (warmEp.isEmpty()) warmEp = Json.str(epObjs.get(0));
                String warmMode = ("dub".equalsIgnoreCase(q.getOrDefault("mode", "sub")) && hasDub) ? "dub" : "sub";
                final String fMiruro = miruroId;
                final String fEp = warmEp.isEmpty() ? "1" : warmEp;
                final String fMode = warmMode;
                bgExec.submit(() -> aniCli.prewarmStreams(fMiruro, fEp, fMode));
            }
        } else {
            if (resolvedAlId <= 0 && !searchTitle.isEmpty()) {
                try {
                    Map<String, Object> mangaAdapt = aniList.findAnimeAdaptationByTitle(searchTitle);
                    if (mangaAdapt.containsKey("relations")) {
                        detail.put("title", searchTitle);
                        detail.put("noAnimeAdaptation", findBestAnimeAdaptation(mangaAdapt) == null);
                    }
                } catch (Exception ignored) {}
            }
            detail.put("miruroId", "");
            detail.put("episodes", List.of());
            detail.put("totalEpisodes", 0);
            detail.put("dubCount", 0);
            detail.put("hasDub", false);
        }
        animeDetailCache.put(cacheKey, new Object[]{ System.currentTimeMillis() + 2 * 60_000L, detail });
        HttpSupport.sendJson(ex, 200, detail);
    }

    private static Map<String, Object> findBestAnimeAdaptation(Map<String, Object> alDetail) {
        Map<String, Object> best = null;
        int bestScore = -1;
        for (Object rObj : Json.asList(alDetail.get("relations"))) {
            Map<String, Object> rel = Json.asMap(rObj);
            if (!"ANIME".equalsIgnoreCase(Json.str(rel, "type"))) continue;
            String relType = Json.str(rel, "relationType");
            if (!"ADAPTATION".equalsIgnoreCase(relType) && !"SOURCE".equalsIgnoreCase(relType)) continue;
            String status = Json.str(rel, "status");
            String format = Json.str(rel, "format");
            int score = 0;
            if (!"NOT_YET_RELEASED".equalsIgnoreCase(status)) score += 100;
            if ("TV".equalsIgnoreCase(format)) score += 30;
            else if ("ONA".equalsIgnoreCase(format)) score += 20;
            else if ("MOVIE".equalsIgnoreCase(format)) score += 10;
            if (score > bestScore) {
                bestScore = score;
                best = rel;
            }
        }
        return best;
    }

    private static void addNormalizedTitle(Set<String> set, String title) {
        String norm = normalizeTitle(title);
        if (!norm.isEmpty()) set.add(norm);
    }

    private static String normalizeTitle(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    private void handleAnimeStream(MiniHttpServer.HttpContext ex, Map<String, String> q) throws Exception {
        String miruroId = q.getOrDefault("id", "").trim();
        String ep = q.getOrDefault("ep", "1").trim();
        String mode = q.getOrDefault("mode", "sub").trim();
        String quality = q.getOrDefault("quality", "best").trim();
        String title = q.getOrDefault("title", "").trim();
        int nth = parseInt(q.get("nth"), 1);

        if (miruroId.isEmpty()) {
            HttpSupport.sendJson(ex, 400, Map.of("error", "Missing miruro id"));
            return;
        }
        Map<String, Object> cfg = store.loadConfig();
        HttpSupport.sendJson(ex, 200, aniCli.resolveStreams(miruroId, ep, mode, quality, title, nth, cfg));
    }

    private void handleLibrary(MiniHttpServer.HttpContext ex) throws IOException {
        if ("DELETE".equalsIgnoreCase(ex.method())) {
            HttpSupport.sendJson(ex, 200, store.clearHistory());
        } else {
            HttpSupport.sendJson(ex, 200, store.loadLibrary());
        }
    }

    private void handleLibraryExport(MiniHttpServer.HttpContext ex, Map<String, String> q) throws IOException {
        Map<String, Object> payload = store.exportBackup();
        if ("1".equals(q.get("download"))) {
            ex.setHeader("Content-Disposition", "attachment; filename=\"psi-library-backup.json\"");
        }
        HttpSupport.sendJson(ex, 200, payload);
    }

    private void handleLibraryImport(MiniHttpServer.HttpContext ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.method())) {
            HttpSupport.sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
        boolean merge = !"replace".equalsIgnoreCase(Json.str(body, "mode"))
            && (!body.containsKey("merge") || Json.boolVal(body.get("merge"), true));
        HttpSupport.sendJson(ex, 200, store.importBackup(body, merge));
    }

    private Map<String, Object> handleSearchSuggest(Map<String, String> q) throws Exception {
        String query = q.getOrDefault("q", "").trim();
        String scope = q.getOrDefault("scope", "all").trim().toLowerCase(Locale.ROOT);
        String source = q.getOrDefault("source", "atsu").trim().toLowerCase(Locale.ROOT);
        if (query.length() < 2) {
            return Map.of("items", List.of(), "query", query, "scope", scope, "source", source);
        }
        String cacheKey = scope + "|" + source + "|" + query.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        Object[] cached = suggestCache.get(cacheKey);
        if (cached != null && now < (Long) cached[0]) {
            @SuppressWarnings("unchecked")
            Map<String, Object> val = (Map<String, Object>) cached[1];
            return val;
        }

        boolean wantAnime = "all".equals(scope) || "anime".equals(scope);
        boolean wantComics = !"anime".equals(scope);
        Future<List<Map<String, Object>>> animeFut = wantAnime ? bgExec.submit(() -> {
            try { return aniList.suggestAnime(query, "anime".equals(scope) ? 8 : 5); }
            catch (Exception e) { return List.<Map<String, Object>>of(); }
        }) : null;
        Future<List<Map<String, Object>>> comicFut = wantComics ? bgExec.submit(() -> {
            try { return suggestComics(scope, source, query, "all".equals(scope) ? 6 : 8); }
            catch (Exception e) { return List.<Map<String, Object>>of(); }
        }) : null;

        List<Map<String, Object>> combined = new ArrayList<>();
        if (animeFut != null) combined.addAll(animeFut.get());
        if (comicFut != null) combined.addAll(comicFut.get());

        String qNorm = normalizeTitle(query);
        combined.sort((a, b) -> Integer.compare(scoreSuggestion(qNorm, b), scoreSuggestion(qNorm, a)));
        int maxItems = "all".equals(scope) ? 10 : 8;
        if (combined.size() > maxItems) {
            combined = new ArrayList<>(combined.subList(0, maxItems));
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("items", combined);
        res.put("query", query);
        res.put("scope", scope);
        res.put("source", source);
        suggestCache.put(cacheKey, new Object[]{ now + 2 * 60 * 1000L, res });
        return res;
    }

    private List<Map<String, Object>> suggestComics(String scope, String source, String query, int limit) throws Exception {
        String type = "all".equals(scope) ? "all" : scope;
        Map<String, Object> raw = switch (source) {
            case "weebcentral" -> {
                try { yield weebCentral.browse(type, query, "followedCount", 1, limit); }
                catch (Exception e) { yield atsu.browse(type, query, "followedCount", 1, limit); }
            }
            case "mangapill" -> {
                try { yield mangaPill.browse(type, query, limit); }
                catch (Exception e) { yield atsu.browse(type, query, "followedCount", 1, limit); }
            }
            case "mangadex" -> {
                try { yield mangaDex.browse(type, query, "followedCount", 1, limit); }
                catch (Exception e) { yield atsu.browse(type, query, "followedCount", 1, limit); }
            }
            default -> atsu.browse(type, query, "followedCount", 1, limit);
        };
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object obj : Json.asList(raw.get("items"))) {
            out.add(Json.asMap(obj));
        }
        return out;
    }

    private static int scoreSuggestion(String qNorm, Map<String, Object> item) {
        String t = normalizeTitle(Json.str(item, "title"));
        String r = normalizeTitle(Json.str(item, "romajiTitle"));
        int s = 0;
        if (!qNorm.isEmpty()) {
            if (t.equals(qNorm) || r.equals(qNorm)) s += 1000;
            else if (t.startsWith(qNorm) || r.startsWith(qNorm)) s += 500;
            else if (t.contains(qNorm) || r.contains(qNorm)) s += 200;
        }
        s += Json.numInt(item.get("averageScore"), 0);
        return s;
    }

    private void handleStatic(MiniHttpServer.HttpContext ex) throws IOException {
        String reqPath = ex.path();
        if (reqPath == null || reqPath.equals("/") || reqPath.isEmpty()) {
            reqPath = "/index.html";
        }
        String rel = reqPath.startsWith("/") ? reqPath.substring(1) : reqPath;
        if (rel.contains("..")) rel = "index.html";

        byte[] bytes = loadStaticAsset(rel);
        String servedName = rel;
        if (bytes == null) {
            servedName = "index.html";
            bytes = loadStaticAsset("index.html");
        }
        if (bytes == null) {
            ex.sendEmpty(404);
            return;
        }
        ex.setHeader("Cache-Control", servedName.equals("hls.min.js") || servedName.equals("logo.png")
            ? "public, max-age=86400" : "no-store");
        ex.sendBytes(200, HttpSupport.mimeType(servedName), bytes);
    }

    private byte[] loadStaticAsset(String rel) throws IOException {
        if (assets != null) {
            byte[] cached = staticCache.get(rel);
            if (cached != null) return cached;
            try {
                byte[] loaded = assets.loadAsset(rel);
                if (loaded != null) {
                    staticCache.put(rel, loaded);
                    return loaded;
                }
            } catch (IOException ignored) {}
            return null;
        }
        Path target = publicDir.resolve(rel).normalize();
        if (!target.startsWith(publicDir) || !Files.isRegularFile(target)) {
            return null;
        }
        return Files.readAllBytes(target);
    }

    private void handleTrackerConnect(MiniHttpServer.HttpContext ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.method())) {
            HttpSupport.sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        Map<String, Object> body = Json.asMap(Json.parse(ex.bodyString()));
        String service = Json.str(body, "service").trim().toLowerCase(Locale.ROOT);
        String action = Json.str(body, "action").trim().toLowerCase(Locale.ROOT);
        Map<String, Object> res = switch (service) {
            case "anilist" -> !Json.str(body, "code").isEmpty()
                ? trackers.connectAniListCode(Json.str(body, "clientId"), Json.str(body, "clientSecret"), Json.str(body, "code"), Json.str(body, "redirectUri"))
                : trackers.connectAniListToken(Json.str(body, "token"));
            case "mal" -> "start-pkce".equals(action)
                ? trackers.startMalOAuth(Json.str(body, "clientId"), Json.str(body, "redirectUri"))
                : (!Json.str(body, "code").isEmpty()
                    ? trackers.finishMalOAuth(Json.str(body, "code"), Json.str(body, "redirectUri"))
                    : trackers.connectMalToken(Json.str(body, "token")));
            case "google" -> trackers.connectGoogleToken(Json.str(body, "token"));
            default -> throw new IllegalArgumentException("Unknown tracker service: " + service);
        };
        HttpSupport.sendJson(ex, 200, res);
    }

    private void handleTrackerSync(MiniHttpServer.HttpContext ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.method())) {
            HttpSupport.sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        Map<String, Object> body = ex.bodyString().isBlank() ? Map.of() : Json.asMap(Json.parse(ex.bodyString()));
        String service = Json.str(body, "service").trim().toLowerCase(Locale.ROOT);
        String mode = Json.str(body, "mode").trim();
        Map<String, Object> out = switch (service) {
            case "anilist" -> trackers.pullAniList(store);
            case "mal" -> trackers.pullMal(store);
            case "google" -> trackers.syncGoogleDrive(store, mode.isEmpty() ? "sync" : mode);
            case "all" -> {
                Map<String, Object> st = trackers.getPublicStatus();
                int total = 0;
                List<String> synced = new ArrayList<>();
                if (Json.boolVal(Json.asMap(st.get("anilist")).get("connected"), false)) {
                    Map<String, Object> r = trackers.pullAniList(store);
                    total += Json.numInt(r.get("syncedCount"), 0);
                    synced.add("anilist");
                }
                if (Json.boolVal(Json.asMap(st.get("mal")).get("connected"), false)) {
                    Map<String, Object> r = trackers.pullMal(store);
                    total += Json.numInt(r.get("syncedCount"), 0);
                    synced.add("mal");
                }
                if (Json.boolVal(Json.asMap(st.get("google")).get("connected"), false)) {
                    trackers.syncGoogleDrive(store, "sync");
                    synced.add("google");
                }
                yield Map.of("ok", true, "syncedServices", synced, "syncedCount", total, "status", trackers.getPublicStatus(), "library", store.loadLibrary());
            }
            default -> throw new IllegalArgumentException("Unknown sync service: " + service);
        };
        HttpSupport.sendJson(ex, 200, out);
    }

    private void handleMalOAuthCallback(MiniHttpServer.HttpContext ex, Map<String, String> q) throws IOException {
        String code = q.getOrDefault("code", "");
        String err = q.getOrDefault("error", "");
        String msg;
        int status = 200;
        if (!err.isEmpty()) {
            status = 400;
            msg = "MyAnimeList sign-in cancelled: " + err;
        } else if (code.isEmpty()) {
            status = 400;
            msg = "Missing authorization code from MyAnimeList.";
        } else {
            try {
                trackers.finishMalOAuth(code, "");
                msg = "MyAnimeList connected to Psi! You can close this window and return to Psi.";
            } catch (Exception e) {
                status = 500;
                msg = "MyAnimeList connection error: " + e.getMessage();
            }
        }
        String html = "<!doctype html><html><body style='background:#140f0a;color:#fff8ee;font-family:sans-serif;padding:32px;text-align:center'>"
            + "<h2>Psi Tracker Link</h2><p>" + msg.replace("<", "&lt;") + "</p>"
            + "<script>try{if(window.opener){window.opener.postMessage({type:'psi-mal-connected'},'*');}setTimeout(()=>window.close(),1500);}catch(e){}</script>"
            + "</body></html>";
        ex.setHeader("Cache-Control", "no-store");
        ex.sendBytes(status, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    private static int parseInt(String val, int fallback) {
        if (val == null || val.isBlank()) return fallback;
        try { return Integer.parseInt(val.trim()); }
        catch (NumberFormatException e) { return fallback; }
    }

    private static long parseLong(String val, long fallback) {
        if (val == null || val.isBlank()) return fallback;
        try { return Long.parseLong(val.trim()); }
        catch (NumberFormatException e) { return fallback; }
    }
}
