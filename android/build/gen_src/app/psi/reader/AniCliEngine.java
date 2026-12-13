package app.psi.reader;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * Dual-mode ani-cli integration engine (https://github.com/pystardust/ani-cli v5.2.2):
 *  1) Native Java ani-cli Core: mirrors miruro_search / miruro_episodes / miruro_media / miruro_m3u8
 *     and animeschedule.net countdowns natively on Windows with zero shell dependencies.
 *  2) External ani-cli Bridge: invokes the vendored or system ani-cli script via bash/WSL when installed,
 *     and supports launching mpv/vlc externally.
 */
public final class AniCliEngine {
    public static final String MIRURO_BASE = "https://miruro.cx";
    public static final String ANIMESCHEDULE_BASE = "https://animeschedule.net";
    public static final String ANI_CLI_REPO = "https://github.com/pystardust/ani-cli";
    public static final String ANI_CLI_VERSION = "5.2.2";

    private static final Pattern EP_PATTERN = Pattern.compile("(?:[,{;]number:|\\.number=)([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern HOISTED_ARRAY_ENTRY = Pattern.compile("([a-zA-Z_$][a-zA-Z0-9_$]*)\\[(\\d+)\\]=(\\{[^;]*?\\})(?=;|,|\\s)");
    private static final Pattern HOISTED_ARRAY_HEAD = Pattern.compile("([a-zA-Z_$][a-zA-Z0-9_$]*)\\[(\\d+)\\]\\s*=\\s*\\{");
    private static final Pattern HOISTED_STRING_ASSIGN = Pattern.compile("(?:^|[;,(])([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*=\\s*(\"https?://[^\"]+\"|'https?://[^']+')");
    private static final Pattern HLS_MAP_URI = Pattern.compile("^#EXT-X-MAP:.*URI=\"([^\"]+)\"");
    private static final Pattern STREAM_INF_RES = Pattern.compile("RESOLUTION=\\d+x(\\d+)");
    private static final Pattern EXT_X_MEDIA_URI = Pattern.compile("^#EXT-X-MEDIA:.*TYPE=AUDIO.*URI=\"([^\"]+)\"");
    private static final Pattern EP_COUNTS_OBJ = Pattern.compile("episode_counts:(\\{[^}]*\\})");
    private static final Map<String, Integer> VERIFIED_HOST_SCORE = new ConcurrentHashMap<>();
    private static volatile Boolean cachedWslReady = null;

    private final Path projectRoot;
    private final Path vendoredScript;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<String, Object[]> memCache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Map<String, Object>>> inFlightStreams = new ConcurrentHashMap<>();

    public AniCliEngine(Path projectRoot) {
        this.projectRoot = projectRoot;
        this.vendoredScript = projectRoot.resolve("vendor").resolve("ani-cli").resolve("ani-cli");
    }

    @SuppressWarnings("unchecked")
    private <T> T getCached(String key) {
        Object[] e = memCache.get(key);
        if (e == null) return null;
        if (System.currentTimeMillis() > (Long) e[0]) {
            memCache.remove(key);
            return null;
        }
        return (T) e[1];
    }

    private void putCached(String key, Object val, long ttlMs) {
        memCache.put(key, new Object[]{ System.currentTimeMillis() + ttlMs, val });
    }

    public Map<String, Object> detectEnvironment(Map<String, Object> config) {
        Map<String, Object> env = new LinkedHashMap<>();
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (!isWin) {
            env.put("repoUrl", ANI_CLI_REPO);
            env.put("scriptVersion", ANI_CLI_VERSION);
            env.put("vendoredScriptPath", "");
            env.put("vendoredScriptExists", false);
            env.put("bashPath", "");
            env.put("wslReady", false);
            env.put("systemAniCliPath", "");
            env.put("mpvPath", "");
            env.put("vlcPath", "");
            env.put("externalCliReady", false);
            env.put("activeMode", "native-java");
            return env;
        }
        String customBash = Json.str(config, "bashPath");
        String customCli = Json.str(config, "aniCliPath");
        String customMpv = Json.str(config, "mpvPath");
        String customVlc = Json.str(config, "vlcPath");

        String userProfile = System.getenv("USERPROFILE");
        boolean hasUserProfile = userProfile != null && !userProfile.isBlank();

        String bash = firstExisting(customBash,
            findOnPath("bash.exe"),
            "C:\\Program Files\\Git\\bin\\bash.exe",
            "C:\\Program Files\\Git\\usr\\bin\\bash.exe",
            hasUserProfile ? userProfile + "\\scoop\\apps\\git\\current\\bin\\bash.exe" : ""
        );
        boolean wslReady = hasUserProfile && checkWslReady();
        String sysCli = firstExisting(customCli,
            findOnPath("ani-cli"),
            hasUserProfile ? userProfile + "\\scoop\\shims\\ani-cli.cmd" : ""
        );
        String mpv = firstExisting(customMpv,
            findOnPath("mpv.exe"),
            findOnPath("mpv"),
            hasUserProfile ? userProfile + "\\scoop\\shims\\mpv.exe" : ""
        );
        String vlc = firstExisting(customVlc,
            findOnPath("vlc.exe"),
            findOnPath("vlc"),
            "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe",
            "C:\\Program Files (x86)\\VideoLAN\\VLC\\vlc.exe"
        );

        boolean hasVendored = Files.isRegularFile(vendoredScript);
        boolean externalCliReady = (!bash.isEmpty() && (!sysCli.isEmpty() || hasVendored)) || wslReady;

        env.put("repoUrl", ANI_CLI_REPO);
        env.put("scriptVersion", ANI_CLI_VERSION);
        env.put("vendoredScriptPath", vendoredScript.toString());
        env.put("vendoredScriptExists", hasVendored);
        env.put("bashPath", bash);
        env.put("wslReady", wslReady);
        env.put("systemAniCliPath", sysCli);
        env.put("mpvPath", mpv);
        env.put("vlcPath", vlc);
        env.put("externalCliReady", externalCliReady);
        env.put("activeMode", resolveActiveEngine(config, externalCliReady));
        return env;
    }

    private String resolveActiveEngine(Map<String, Object> config, boolean externalCliReady) {
        String pref = Json.str(config, "engineMode");
        if ("cli".equals(pref) && externalCliReady) return "external-cli";
        return "native-java";
    }

    public List<Map<String, Object>> search(String query) throws IOException, InterruptedException {
        String cleanQ = query == null ? "" : query.trim();
        String cacheKey = "search|" + cleanQ.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> cached = getCached(cacheKey);
        if (cached != null) return cached;
        String encoded = HttpSupport.urlEncode(cleanQ);
        String html = HttpSupport.httpGetText(
            MIRURO_BASE + "/search?q=" + encoded,
            HttpSupport.BROWSER_UA, MIRURO_BASE + "/", MIRURO_BASE, Duration.ofSeconds(12)
        );
        int idx = html.indexOf("items:[");
        if (idx < 0) return List.of();
        String arraySlice = extractBalanced(html, idx + "items:".length(), '[', ']');
        if (arraySlice == null) return List.of();

        Object parsed = Json.parseJsLiteral(arraySlice);
        List<Map<String, Object>> results = new ArrayList<>();
        int index = 1;
        for (Object obj : Json.asList(parsed)) {
            Map<String, Object> item = Json.asMap(obj);
            String id = Json.str(item, "id");
            if (id.isEmpty()) continue;

            Map<String, Object> ext = Json.asMap(item.get("external_ids"));
            String anilistId = firstListStr(ext.get("anilist"));
            String malId = firstListStr(ext.get("mal"));

            Map<String, Object> titleMap = Json.asMap(item.get("title"));
            String english = Json.str(titleMap, "english");
            String romaji = Json.str(titleMap, "romaji");
            String nativeTitle = Json.str(titleMap, "native");
            String displayTitle = !english.isEmpty() ? english : (!romaji.isEmpty() ? romaji : nativeTitle);

            Map<String, Object> counts = Json.asMap(item.get("episode_counts"));
            Map<String, Object> norm = new LinkedHashMap<>();
            norm.put("miruroId", id);
            norm.put("searchIndex", index++);
            norm.put("anilistId", anilistId);
            norm.put("malId", malId);
            norm.put("title", displayTitle);
            norm.put("romajiTitle", romaji);
            norm.put("nativeTitle", nativeTitle);
            norm.put("format", Json.str(item, "format"));
            norm.put("status", Json.str(item, "status"));
            norm.put("episodeCount", Json.numInt(item.get("episode_count"), 0));
            norm.put("subCount", Json.numInt(counts.get("sub"), Json.numInt(counts.get("raw"), 0)));
            norm.put("dubCount", Json.numInt(counts.get("dub"), 0));
            norm.put("seasonYear", Json.numInt(item.get("season_year"), 0));
            norm.put("averageScore", Json.numInt(item.get("average_score"), 0));
            norm.put("description", Json.str(item, "description"));
            norm.put("coverUrl", Json.str(item, "cover_url"));
            norm.put("bannerUrl", Json.str(item, "banner_url"));
            norm.put("coverColor", Json.str(item, "cover_color"));
            results.add(norm);
        }
        putCached(cacheKey, results, 3 * 60 * 1000L);
        return results;
    }

    private String fetchWatchHtml(String miruroId, String ep) throws IOException {
        String cleanEp = (ep == null || ep.isBlank()) ? "1" : ep.trim();
        String htmlKey = "watchHtml|" + miruroId + "|" + cleanEp;
        String cachedHtml = getCached(htmlKey);
        if (cachedHtml != null) return cachedHtml;
        String watchUrl = MIRURO_BASE + "/watch/" + HttpSupport.urlEncode(miruroId) + "/x?ep=" + HttpSupport.urlEncode(cleanEp);
        String html = HttpSupport.httpGetText(watchUrl, HttpSupport.BROWSER_UA, MIRURO_BASE + "/", MIRURO_BASE, Duration.ofSeconds(10));
        putCached(htmlKey, html, 90 * 1000L);
        return html;
    }

    private static List<Object> parseTracksFromHtml(String html) {
        int tracksIdx = html.indexOf("tracks:[");
        if (tracksIdx < 0) return List.of();
        String tracksSlice = extractBalanced(html, tracksIdx + "tracks:".length(), '[', ']');
        if (tracksSlice == null) return List.of();
        Map<String, Object> scope = parseMiruroScriptScope(html, tracksIdx);
        Object parsed = Json.parseJsLiteral(tracksSlice);
        return Json.asList(resolveScopeVars(parsed, scope, 0));
    }

    private static boolean hasPlayableMode(List<Object> tracks, String targetTrack) {
        for (Object tObj : tracks) {
            Map<String, Object> tm = Json.asMap(tObj);
            if (!targetTrack.equals(Json.str(tm, "track"))) continue;
            for (Object pObj : Json.asList(tm.get("providers"))) {
                Map<String, Object> prov = Json.asMap(pObj);
                for (Object sObj : Json.asList(prov.get("servers"))) {
                    Map<String, Object> srv = Json.asMap(sObj);
                    for (Object stObj : Json.asList(srv.get("streams"))) {
                        String u = Json.str(Json.asMap(stObj), "url");
                        if (u.startsWith("http://") || u.startsWith("https://")) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    public Map<String, Object> episodes(String miruroId) throws IOException, InterruptedException {
        String cacheKey = "eps|" + miruroId;
        Map<String, Object> cached = getCached(cacheKey);
        if (cached != null) return cached;
        String html = fetchWatchHtml(miruroId, "1");
        Map<Double, String> dedup = new TreeMap<>();
        Matcher m = EP_PATTERN.matcher(html);
        while (m.find()) {
            String raw = m.group(1);
            try {
                dedup.putIfAbsent(Double.parseDouble(raw), raw);
            } catch (NumberFormatException ignored) {}
        }
        List<String> epList = new ArrayList<>(dedup.values());
        List<Object> tracks = parseTracksFromHtml(html);
        int subCount = 0;
        int dubCount = 0;
        boolean countsPresent = false;
        // Anchor episode_counts strictly to this anime's media block so recommendation cards never fake hasDub=true
        int mediaPos = html.indexOf("media:{id:\"" + miruroId + "\"");
        if (mediaPos >= 0) {
            String mediaObj = extractBalanced(html, mediaPos + "media:".length(), '{', '}');
            if (mediaObj != null) {
                Matcher cm = EP_COUNTS_OBJ.matcher(mediaObj);
                if (cm.find()) {
                    try {
                        Map<String, Object> counts = Json.asMap(Json.parseJsLiteral(cm.group(1)));
                        countsPresent = true;
                        subCount = Json.numInt(counts.get("sub"), Json.numInt(counts.get("raw"), 0));
                        dubCount = Json.numInt(counts.get("dub"), 0);
                    } catch (Exception ignored) {}
                }
            }
        }
        boolean trackHasDub = tracks.isEmpty() ? html.contains("track:\"dub\"") : hasPlayableMode(tracks, "dub");
        boolean hasDub = countsPresent ? (dubCount > 0 || trackHasDub) : trackHasDub;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("miruroId", miruroId);
        out.put("episodes", epList);
        out.put("totalEpisodes", epList.size());
        out.put("subCount", subCount > 0 ? subCount : epList.size());
        out.put("dubCount", dubCount);
        out.put("hasDub", hasDub);
        putCached(cacheKey, out, 3 * 60 * 1000L);
        return out;
    }

    public Map<String, Object> resolveStreams(
            String miruroId,
            String ep,
            String mode,
            String quality,
            String title,
            int searchIndex,
            Map<String, Object> config
    ) throws IOException, InterruptedException {
        String enginePref = Json.str(config, "engineMode");
        if ("cli".equals(enginePref) && !title.isBlank() && searchIndex > 0) {
            Map<String, Object> env = detectEnvironment(config);
            if (Json.boolVal(env.get("externalCliReady"), false)) {
                try {
                    Map<String, Object> cliRes = resolveViaExternalCli(title, searchIndex, ep, mode, quality, env);
                    cliRes.put("engineUsed", "external-cli");
                    cliRes.put("cliCommand", buildCliCommand(title, ep, mode, quality, searchIndex));
                    return cliRes;
                } catch (Exception ignored) {
                    // Fall back seamlessly to native Java ani-cli core
                }
            }
        }

        Map<String, Object> nativeRes = resolveNativeStreams(miruroId, ep, mode, quality);
        nativeRes.put("engineUsed", "native-java");
        nativeRes.put("cliCommand", buildCliCommand(title, ep, mode, quality, searchIndex));
        return nativeRes;
    }

    public void prewarmStreams(String miruroId, String ep, String mode) {
        if (miruroId == null || miruroId.isBlank()) return;
        try {
            resolveNativeStreams(miruroId, (ep == null || ep.isBlank()) ? "1" : ep, (mode == null || mode.isBlank()) ? "sub" : mode, "best");
        } catch (Exception ignored) {}
    }

    public Map<String, Object> resolveNativeStreams(String miruroId, String ep, String mode, String preferredQuality)
            throws IOException, InterruptedException {
        String reqMode = "dub".equalsIgnoreCase(mode) ? "dub" : "sub";
        String cacheKey = "streams|" + miruroId + "|" + ep + "|" + reqMode;
        Map<String, Object> cached = getCached(cacheKey);
        if (cached != null) {
            return copyWithSelected(cached, preferredQuality);
        }

        CompletableFuture<Map<String, Object>> mine = new CompletableFuture<>();
        CompletableFuture<Map<String, Object>> existing = inFlightStreams.putIfAbsent(cacheKey, mine);
        if (existing != null) {
            try {
                Map<String, Object> shared = existing.get(9, TimeUnit.SECONDS);
                return copyWithSelected(shared, preferredQuality);
            } catch (ExecutionException ee) {
                if (ee.getCause() instanceof IOException ioe) throw ioe;
                throw new IOException(ee.getCause() != null ? ee.getCause().getMessage() : "Stream resolution failed");
            } catch (TimeoutException te) {
                throw new IOException("Timed out waiting for stream resolution");
            }
        }

        try {
            Map<String, Object> computed = resolveNativeStreamsUncached(miruroId, ep, mode, reqMode, preferredQuality, cacheKey);
            mine.complete(computed);
            return computed;
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            if (t instanceof IOException ioe) throw ioe;
            if (t instanceof InterruptedException ie) throw ie;
            if (t instanceof RuntimeException re) throw re;
            throw new IOException(t);
        } finally {
            inFlightStreams.remove(cacheKey, mine);
        }
    }

    private static Map<String, Object> copyWithSelected(Map<String, Object> src, String preferredQuality) {
        Map<String, Object> copy = new LinkedHashMap<>(src);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cachedStreams = (List<Map<String, Object>>) copy.get("streams");
        if (cachedStreams != null && !cachedStreams.isEmpty()) {
            copy.put("selected", selectPreferredQuality(cachedStreams, preferredQuality));
        }
        return copy;
    }

    private Map<String, Object> resolveNativeStreamsUncached(
            String miruroId, String ep, String mode, String reqMode, String preferredQuality, String cacheKey
    ) throws IOException, InterruptedException {
        String html = fetchWatchHtml(miruroId, ep);
        int tracksIdx = html.indexOf("tracks:[");
        if (tracksIdx < 0) {
            throw new IOException("No stream tracks found for episode " + ep);
        }

        String prefixWindow = html.substring(Math.max(0, tracksIdx - 12000), tracksIdx);
        Map<String, List<Map<String, Object>>> hoistedArrays = parseHoistedArrays(prefixWindow);
        Map<String, Object> scope = parseMiruroScriptScope(html, tracksIdx);

        String tracksSlice = extractBalanced(html, tracksIdx + "tracks:".length(), '[', ']');
        if (tracksSlice == null) {
            throw new IOException("Malformed tracks payload from Miruro");
        }
        Object resolvedObj = resolveScopeVars(Json.parseJsLiteral(tracksSlice), scope, 0);
        List<Object> tracks = Json.asList(resolvedObj);

        List<String> availableModes = new ArrayList<>();
        for (Object tObj : tracks) {
            String tName = Json.str(Json.asMap(tObj), "track");
            if (!tName.isEmpty() && !availableModes.contains(tName) && hasPlayableMode(tracks, tName)) {
                availableModes.add(tName);
            }
        }

        boolean epHasDub = availableModes.contains("dub");
        boolean dubFallback = false;
        String resolvedMode = reqMode;
        List<String> wanted;
        if ("dub".equals(reqMode)) {
            if (epHasDub) {
                wanted = List.of("dub");
            } else {
                wanted = List.of("ssub", "sub");
                resolvedMode = "sub";
                dubFallback = true;
            }
        } else {
            wanted = List.of("ssub", "sub");
        }

        List<Map<String, Object>> subtitleTracks = new ArrayList<>();
        Set<String> seenSubs = new HashSet<>();
        Set<String> seenStreamUrls = new HashSet<>();
        record Candidate(String track, String provider, String server, String rawUrl, String format, String rawQ, String ref, String orig) {}
        List<Candidate> allCandidates = new ArrayList<>();

        for (String want : wanted) {
            Map<String, Object> chosenTrack = null;
            for (Object tObj : tracks) {
                Map<String, Object> tm = Json.asMap(tObj);
                if (want.equals(Json.str(tm, "track"))) {
                    chosenTrack = tm;
                    break;
                }
            }
            if (chosenTrack == null) continue;

            for (Object pObj : Json.asList(chosenTrack.get("providers"))) {
                Map<String, Object> prov = Json.asMap(pObj);
                String providerName = Json.str(prov, "provider");
                List<Object> servers = Json.asList(prov.get("servers"));
                String provReferer = "";
                String provOrigin = "";
                if (!servers.isEmpty()) {
                    Map<String, Object> firstHeaders = Json.asMap(Json.asMap(servers.get(0)).get("headers"));
                    provReferer = Json.str(firstHeaders, "Referer");
                    provOrigin = Json.str(firstHeaders, "Origin");
                    if (provOrigin.isEmpty() && !provReferer.isEmpty()) {
                        provOrigin = provReferer.replaceAll("^(https?://[^/]+).*", "$1");
                    }
                }
                collectSubtitles(prov.get("subtitles"), hoistedArrays, provReferer, provOrigin, subtitleTracks, seenSubs);

                for (Object sObj : servers) {
                    Map<String, Object> srv = Json.asMap(sObj);
                    String serverName = Json.str(srv, "server");
                    Map<String, Object> headers = Json.asMap(srv.get("headers"));
                    String referer = Json.str(headers, "Referer");
                    String origin = Json.str(headers, "Origin");
                    if (origin.isEmpty() && !referer.isEmpty()) {
                        origin = referer.replaceAll("^(https?://[^/]+).*", "$1");
                    }

                    for (Object stObj : Json.asList(srv.get("streams"))) {
                        Map<String, Object> stream = Json.asMap(stObj);
                        String rawUrl = Json.str(stream, "url");
                        if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) continue;
                        if (!seenStreamUrls.add(rawUrl)) continue;
                        String format = Json.str(stream, "format");
                        String rawQ = Json.str(stream, "quality");
                        allCandidates.add(new Candidate(want, providerName, serverName, rawUrl, format, rawQ, referer, origin));
                    }
                }
            }
        }

        List<Candidate> healthyCandidates = new ArrayList<>();
        for (Candidate c : allCandidates) {
            if (!HttpSupport.isHostUnhealthy(c.rawUrl())) {
                healthyCandidates.add(c);
            }
        }
        List<Candidate> toProbe = healthyCandidates.isEmpty() ? allCandidates : healthyCandidates;
        toProbe.sort((a, b) -> {
            int sa = VERIFIED_HOST_SCORE.getOrDefault(HttpSupport.hostOf(a.rawUrl()), 900);
            int sb = VERIFIED_HOST_SCORE.getOrDefault(HttpSupport.hostOf(b.rawUrl()), 900);
            if (sa != sb) return Integer.compare(sa, sb);
            int ta = "ssub".equals(a.track()) ? 0 : 1;
            int tb = "ssub".equals(b.track()) ? 0 : 1;
            return Integer.compare(ta, tb);
        });
        if (toProbe.size() > 14) {
            toProbe = toProbe.subList(0, 14);
        }

        CompletionService<List<Map<String, Object>>> cs = new ExecutorCompletionService<>(pool);
        int submitted = 0;
        for (Candidate c : toProbe) {
            cs.submit(() -> expandStream(
                c.track(), c.provider(), c.server(), c.rawUrl(), c.format(), c.rawQ(), c.ref(), c.orig()
            ));
            submitted++;
        }

        // Probe child playlist + first segment in parallel; wait until at least one verified mirror responds, then short 420ms grace
        List<Map<String, Object>> allStreams = new ArrayList<>();
        long startMs = System.currentTimeMillis();
        long noVerifiedDeadline = startMs + 3400L;
        long maxDeadline = startMs + 3600L;
        long graceDeadline = Long.MAX_VALUE;
        boolean haveVerified = false;
        for (int i = 0; i < submitted; i++) {
            long now = System.currentTimeMillis();
            long rem = !haveVerified
                ? (noVerifiedDeadline - now)
                : (Math.min(maxDeadline, graceDeadline) - now);
            if (rem <= 0L) break;
            try {
                Future<List<Map<String, Object>>> f = cs.poll(rem, TimeUnit.MILLISECONDS);
                if (f == null) break;
                List<Map<String, Object>> res = f.get();
                if (res != null && !res.isEmpty()) {
                    allStreams.addAll(res);
                    if (!haveVerified) {
                        for (Map<String, Object> item : res) {
                            if (Json.boolVal(item.get("verifiedPlayable"), false)) {
                                haveVerified = true;
                                graceDeadline = System.currentTimeMillis() + 420L;
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        if (allStreams.isEmpty()) {
            throw new IOException("No playable sources found for " + mode + " on episode " + ep);
        }

        List<Map<String, Object>> verifiedOnly = new ArrayList<>();
        List<Map<String, Object>> unverifiedOk = new ArrayList<>();
        for (Map<String, Object> s : allStreams) {
            if (Json.boolVal(s.get("verifiedPlayable"), false)) {
                verifiedOnly.add(s);
            } else if (!Json.boolVal(s.get("verifiedFailed"), false)) {
                unverifiedOk.add(s);
            }
        }
        List<Map<String, Object>> streams = !verifiedOnly.isEmpty()
            ? verifiedOnly
            : (!unverifiedOk.isEmpty() ? unverifiedOk : allStreams);

        // Rank: verified segment health first, dub audio match when dub mode, softsub tie-break, top quality tier (>=720p), then fastest mirror latency
        final boolean isDub = "dub".equals(resolvedMode);
        streams.sort((a, b) -> {
            boolean aVer = Json.boolVal(a.get("verifiedPlayable"), false);
            boolean bVer = Json.boolVal(b.get("verifiedPlayable"), false);
            if (aVer != bVer) return bVer ? 1 : -1;

            boolean aFail = Json.boolVal(a.get("verifiedFailed"), false);
            boolean bFail = Json.boolVal(b.get("verifiedFailed"), false);
            if (aFail != bFail) return aFail ? 1 : -1;

            boolean aBad = HttpSupport.isHostUnhealthy(Json.str(a, "directUrl"));
            boolean bBad = HttpSupport.isHostUnhealthy(Json.str(b, "directUrl"));
            if (aBad != bBad) return aBad ? 1 : -1;

            if (isDub) {
                boolean aEng = Json.boolVal(a.get("hasEnglishAudio"), false);
                boolean bEng = Json.boolVal(b.get("hasEnglishAudio"), false);
                if (aEng != bEng) return bEng ? 1 : -1;
            }

            int aH = Json.numInt(a.get("resolutionHeight"), 0);
            int bH = Json.numInt(b.get("resolutionHeight"), 0);
            boolean aAuto = Json.str(a, "quality").startsWith("auto");
            boolean bAuto = Json.str(b, "quality").startsWith("auto");
            int aBucket = aH >= 720 ? (aAuto ? 3 : 2) : 1;
            int bBucket = bH >= 720 ? (bAuto ? 3 : 2) : 1;
            if (aBucket != bBucket) return Integer.compare(bBucket, aBucket);

            int aLat = Json.numInt(a.get("latencyMs"), 5000);
            int bLat = Json.numInt(b.get("latencyMs"), 5000);
            if (Math.abs(aLat - bLat) > 150) return Integer.compare(aLat, bLat);

            boolean aSoft = Json.boolVal(a.get("isSoftSub"), false);
            boolean bSoft = Json.boolVal(b.get("isSoftSub"), false);
            if (aSoft != bSoft) return bSoft ? 1 : -1;

            return Integer.compare(bH, aH);
        });

        // Put default / English subtitles at the top
        subtitleTracks.sort((a, b) -> {
            boolean aDef = Json.boolVal(a.get("isDefault"), false);
            boolean bDef = Json.boolVal(b.get("isDefault"), false);
            if (aDef != bDef) return aDef ? -1 : 1;
            return Json.str(a, "label").compareToIgnoreCase(Json.str(b, "label"));
        });

        Map<String, Object> selected = selectPreferredQuality(streams, preferredQuality);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("miruroId", miruroId);
        out.put("episode", ep);
        out.put("mode", resolvedMode);
        out.put("hasDub", epHasDub);
        out.put("dubFallback", dubFallback);
        out.put("availableModes", availableModes);
        out.put("selected", selected);
        out.put("streams", streams);
        out.put("subtitles", subtitleTracks);
        putCached(cacheKey, out, 90 * 1000L);
        return out;
    }

    private List<Map<String, Object>> expandStream(
            String trackType,
            String provider,
            String server,
            String rawUrl,
            String format,
            String rawQuality,
            String referer,
            String origin
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (HttpSupport.isHostUnhealthy(rawUrl)) {
            return out;
        }
        long t0 = System.currentTimeMillis();
        boolean isSoftSub = "ssub".equals(trackType);
        boolean isHls = format.toLowerCase(Locale.ROOT).contains("hls") || rawUrl.contains(".m3u8");
        if (isHls) {
            try {
                String playlist = HttpSupport.httpGetText(rawUrl, HttpSupport.BROWSER_UA, referer, origin, Duration.ofMillis(2400));
                if (!playlist.contains("#EXTM3U")) return out;

                HttpSupport.cachePlaylist(rawUrl, referer, origin, playlist);
                String masterTok = HttpSupport.registerProxyTarget(rawUrl, referer, origin, true, false);
                String masterProxyUrl = "/api/proxy/m3u8?t=" + masterTok;

                String audioUrl = "";
                boolean hasEnglishAudio = false;
                String[] lines = playlist.replace("\r\n", "\n").split("\n");
                for (String l : lines) {
                    String lt = l.trim();
                    if (lt.startsWith("#EXT-X-MEDIA:") && lt.contains("TYPE=AUDIO")
                            && (lt.toLowerCase(Locale.ROOT).contains("eng") || lt.toLowerCase(Locale.ROOT).contains("english"))) {
                        hasEnglishAudio = true;
                    }
                    Matcher am = EXT_X_MEDIA_URI.matcher(lt);
                    if (am.find() && audioUrl.isEmpty()) {
                        audioUrl = HttpSupport.resolveAbsoluteUrl(java.net.URI.create(rawUrl), am.group(1));
                    }
                }

                List<Map<String, Object>> variants = new ArrayList<>();
                String verifyUrl = "";
                int verifyHeight = -1;
                for (int i = 0; i < lines.length - 1; i++) {
                    String line = lines[i].trim();
                    if (line.startsWith("#EXT-X-STREAM-INF:")) {
                        String next = lines[i + 1].trim();
                        if (next.isEmpty() || next.startsWith("#")) continue;
                        String absVar = HttpSupport.resolveAbsoluteUrl(java.net.URI.create(rawUrl), next);
                        int h = 0;
                        Matcher rm = STREAM_INF_RES.matcher(line);
                        if (rm.find()) {
                            h = Integer.parseInt(rm.group(1));
                        }
                        if (verifyUrl.isEmpty() || (h <= 1080 && h > verifyHeight)) {
                            verifyUrl = absVar;
                            verifyHeight = h;
                        }
                        String qLabel = h > 0 ? (h + "p") : "default";
                        String tok = HttpSupport.registerProxyTarget(absVar, referer, origin, true, false);
                        Map<String, Object> entry = buildStreamEntry(
                            provider, server, qLabel, h, "hls",
                            "/api/proxy/m3u8?t=" + tok, absVar, referer, origin, audioUrl
                        );
                        entry.put("hasEnglishAudio", hasEnglishAudio);
                        entry.put("isSoftSub", isSoftSub);
                        variants.add(entry);
                    }
                }

                // Verify child variant playlist + first segment so 403/timeout mirrors never stall Episode 1
                boolean verifiedPlayable = false;
                boolean verifiedFailed = false;
                String segUrl = null;
                try {
                    String checkPlUrl = verifyUrl.isEmpty() ? rawUrl : verifyUrl;
                    String childPl = checkPlUrl.equals(rawUrl)
                        ? playlist
                        : HttpSupport.httpGetText(checkPlUrl, HttpSupport.BROWSER_UA, referer, origin, Duration.ofMillis(2200));
                    if (!childPl.contains("#EXTM3U")) {
                        throw new IOException("Invalid child playlist");
                    }
                    if (!checkPlUrl.equals(rawUrl)) {
                        HttpSupport.cachePlaylist(checkPlUrl, referer, origin, childPl);
                    }
                    segUrl = extractFirstSegmentUrl(childPl, checkPlUrl);
                    if (segUrl != null) {
                        HttpSupport.httpProbeSegment(segUrl, HttpSupport.BROWSER_UA, referer, origin, Duration.ofMillis(2200));
                    }
                    verifiedPlayable = true;
                    HttpSupport.markHostHealthy(rawUrl);
                    HttpSupport.markHostHealthy(checkPlUrl);
                } catch (Exception probeEx) {
                    verifiedFailed = true;
                    HttpSupport.markHostUnhealthy(rawUrl);
                    if (!verifyUrl.isEmpty()) HttpSupport.markHostUnhealthy(verifyUrl);
                    if (segUrl != null) HttpSupport.markHostUnhealthy(segUrl);
                    VERIFIED_HOST_SCORE.put(HttpSupport.hostOf(rawUrl), 2500);
                }

                int totalMs = (int) Math.max(1L, System.currentTimeMillis() - t0);
                if (verifiedPlayable) {
                    final int measured = totalMs;
                    VERIFIED_HOST_SCORE.compute(HttpSupport.hostOf(rawUrl), (k, prev) -> prev == null ? measured : Math.min(2000, (prev + measured) / 2));
                }

                if (variants.isEmpty()) {
                    Map<String, Object> entry = buildStreamEntry(provider, server, "auto", 720, "hls", masterProxyUrl, rawUrl, referer, origin, audioUrl);
                    entry.put("hasEnglishAudio", hasEnglishAudio);
                    entry.put("isSoftSub", isSoftSub);
                    entry.put("latencyMs", totalMs);
                    entry.put("verifiedPlayable", verifiedPlayable);
                    entry.put("verifiedFailed", verifiedFailed);
                    out.add(entry);
                } else {
                    int topH = variants.stream().mapToInt(v -> Json.numInt(v.get("resolutionHeight"), 0)).max().orElse(1080);
                    Map<String, Object> autoEntry = buildStreamEntry(provider, server, "auto (" + topH + "p)", topH + 1, "hls", masterProxyUrl, rawUrl, referer, origin, audioUrl);
                    autoEntry.put("hasEnglishAudio", hasEnglishAudio);
                    autoEntry.put("isSoftSub", isSoftSub);
                    autoEntry.put("latencyMs", totalMs);
                    autoEntry.put("verifiedPlayable", verifiedPlayable);
                    autoEntry.put("verifiedFailed", verifiedFailed);
                    out.add(autoEntry);
                    for (Map<String, Object> v : variants) {
                        v.put("latencyMs", totalMs);
                        v.put("verifiedPlayable", verifiedPlayable);
                        v.put("verifiedFailed", verifiedFailed);
                    }
                    out.addAll(variants);
                }
            } catch (Exception ignored) {
                HttpSupport.markHostUnhealthy(rawUrl);
                VERIFIED_HOST_SCORE.put(HttpSupport.hostOf(rawUrl), 2500);
            }
        } else {
            int h = parseHeight(rawQuality);
            String qLabel = rawQuality.isEmpty() ? "default" : rawQuality;
            String tok = HttpSupport.registerProxyTarget(rawUrl, referer, origin, false, false);
            Map<String, Object> entry = buildStreamEntry(provider, server, qLabel, h, "mp4", "/api/proxy/asset?t=" + tok, rawUrl, referer, origin, "");
            entry.put("isSoftSub", isSoftSub);
            entry.put("latencyMs", 50);
            entry.put("verifiedPlayable", true);
            out.add(entry);
        }
        return out;
    }

    private static String extractFirstSegmentUrl(String childPlaylist, String baseUrl) {
        java.net.URI base = java.net.URI.create(baseUrl);
        for (String line : childPlaylist.replace("\r\n", "\n").split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("#")) {
                Matcher mm = HLS_MAP_URI.matcher(t);
                if (mm.find()) {
                    return HttpSupport.resolveAbsoluteUrl(base, mm.group(1));
                }
                continue;
            }
            return HttpSupport.resolveAbsoluteUrl(base, t);
        }
        return null;
    }

    private static Map<String, Object> buildStreamEntry(
            String provider, String server, String quality, int height, String format,
            String proxyUrl, String directUrl, String referer, String origin, String audioUrl
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", provider);
        m.put("server", server);
        m.put("quality", quality);
        m.put("resolutionHeight", height);
        m.put("format", format);
        m.put("proxyUrl", proxyUrl);
        m.put("directUrl", directUrl);
        m.put("referer", referer);
        m.put("origin", origin);
        m.put("audioUrl", audioUrl);
        return m;
    }

    private static Map<String, Object> selectPreferredQuality(List<Map<String, Object>> streams, String q) {
        if (q == null || q.isBlank() || "best".equalsIgnoreCase(q)) return streams.get(0);
        if ("worst".equalsIgnoreCase(q)) return streams.get(streams.size() - 1);
        String needle = q.toLowerCase(Locale.ROOT).replace("p", "");
        for (Map<String, Object> s : streams) {
            String sq = Json.str(s, "quality").toLowerCase(Locale.ROOT);
            if (sq.contains(needle)) return s;
        }
        return streams.get(0);
    }

    private static void collectSubtitles(
            Object subField,
            Map<String, List<Map<String, Object>>> hoistedArrays,
            String referer,
            String origin,
            List<Map<String, Object>> out,
            Set<String> seenUrls
    ) {
        List<Object> items = new ArrayList<>();
        if (subField instanceof List<?> l) {
            items.addAll(l);
        } else if (subField instanceof Map<?, ?> m && m.containsKey("$var")) {
            String varName = String.valueOf(m.get("$var"));
            List<Map<String, Object>> hoisted = hoistedArrays.get(varName);
            if (hoisted != null) items.addAll(hoisted);
        }
        for (Object obj : items) {
            if (out.size() >= 14) break;
            Map<String, Object> sub = Json.asMap(obj);
            String file = Json.str(sub, "file");
            String kind = Json.str(sub, "kind").toLowerCase(Locale.ROOT);
            String lang = Json.str(sub, "language");
            String label = Json.str(sub, "label");
            if (file.isEmpty()) continue;
            String fileLower = file.toLowerCase(Locale.ROOT);
            String pathOnly = fileLower.contains("?") ? fileLower.substring(0, fileLower.indexOf('?')) : fileLower;
            if (kind.contains("thumb") || label.toLowerCase(Locale.ROOT).contains("thumb")
                    || pathOnly.endsWith(".jpg") || pathOnly.endsWith(".jpeg")
                    || pathOnly.endsWith(".png") || pathOnly.endsWith(".webp")
                    || pathOnly.endsWith(".gif") || pathOnly.endsWith(".bif")) {
                continue;
            }
            String dedupKey = (lang.isEmpty() ? label : lang).toLowerCase(Locale.ROOT) + "|" + label.toLowerCase(Locale.ROOT);
            if (!seenUrls.add(dedupKey) || !seenUrls.add(file)) continue;
            boolean isDefault = Json.boolVal(sub.get("default"), false) || "en".equalsIgnoreCase(lang) || label.toLowerCase(Locale.ROOT).contains("english");
            String tok = HttpSupport.registerProxyTarget(file, referer, origin, false, true);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("language", lang.isEmpty() ? "en" : lang);
            entry.put("label", label.isEmpty() ? lang : label);
            entry.put("proxyUrl", "/api/proxy/asset?t=" + tok);
            entry.put("directUrl", file);
            entry.put("isDefault", isDefault);
            out.add(entry);
        }
    }

    private static Map<String, Object> parseMiruroScriptScope(String html, int tracksIdx) {
        Map<String, Object> scope = new LinkedHashMap<>();
        try {
            int fnPos = html.lastIndexOf("(function(", tracksIdx);
            if (fnPos < 0 || tracksIdx - fnPos > 160_000) return scope;
            int paramOpen = fnPos + "(function".length();
            int paramClose = findBalancedEnd(html, paramOpen, '(', ')');
            if (paramClose < 0) return scope;
            String paramText = html.substring(paramOpen + 1, paramClose);
            List<String> paramNames = new ArrayList<>();
            for (String p : paramText.split(",")) {
                String pt = p.trim();
                if (!pt.isEmpty()) paramNames.add(pt);
            }

            int bodyOpen = paramClose + 1;
            while (bodyOpen < html.length() && html.charAt(bodyOpen) != '{') bodyOpen++;
            int bodyClose = findBalancedEnd(html, bodyOpen, '{', '}');
            if (bodyClose < 0 || tracksIdx > bodyClose) return scope;

            int argsOpen = bodyClose + 1;
            while (argsOpen < html.length() && Character.isWhitespace(html.charAt(argsOpen))) argsOpen++;
            if (argsOpen < html.length() && html.charAt(argsOpen) == '(') {
                int argsClose = findBalancedEnd(html, argsOpen, '(', ')');
                if (argsClose > argsOpen) {
                    String argsInner = html.substring(argsOpen + 1, argsClose);
                    List<Object> argVals = Json.asList(Json.parseJsLiteral("[" + argsInner + "]"));
                    for (int i = 0; i < Math.min(paramNames.size(), argVals.size()); i++) {
                        Object val = argVals.get(i);
                        if (val instanceof List<?> l) {
                            scope.put(paramNames.get(i), new ArrayList<>(l));
                        } else {
                            scope.put(paramNames.get(i), val);
                        }
                    }
                }
            }

            String bodyPrefix = html.substring(bodyOpen + 1, tracksIdx);
            Matcher sm = HOISTED_STRING_ASSIGN.matcher(bodyPrefix);
            while (sm.find()) {
                try {
                    scope.put(sm.group(1), Json.parseJsLiteral(sm.group(2)));
                } catch (Exception ignored) {}
            }
            Matcher am = HOISTED_ARRAY_HEAD.matcher(bodyPrefix);
            while (am.find()) {
                String varName = am.group(1);
                int idx = Integer.parseInt(am.group(2));
                int bracePos = am.end() - 1;
                int braceEnd = findBalancedEnd(bodyPrefix, bracePos, '{', '}');
                if (braceEnd < 0) continue;
                try {
                    Object item = resolveScopeVars(Json.parseJsLiteral(bodyPrefix.substring(bracePos, braceEnd + 1)), scope, 0);
                    Object cur = scope.get(varName);
                    @SuppressWarnings("unchecked")
                    List<Object> arr = (cur instanceof List<?> existing)
                        ? new ArrayList<>((List<Object>) existing)
                        : new ArrayList<>();
                    while (arr.size() <= idx) arr.add(null);
                    arr.set(idx, item);
                    scope.put(varName, arr);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return scope;
    }

    private static Object resolveScopeVars(Object node, Map<String, Object> scope, int depth) {
        if (node == null || depth > 12 || scope.isEmpty()) return node;
        if (node instanceof Map<?, ?> rawMap) {
            if (rawMap.size() == 1 && rawMap.containsKey("$var")) {
                String varName = String.valueOf(rawMap.get("$var"));
                if (scope.containsKey(varName)) {
                    return resolveScopeVars(scope.get(varName), scope, depth + 1);
                }
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : rawMap.entrySet()) {
                out.put(String.valueOf(e.getKey()), resolveScopeVars(e.getValue(), scope, depth + 1));
            }
            return out;
        }
        if (node instanceof List<?> rawList) {
            List<Object> out = new ArrayList<>(rawList.size());
            for (Object item : rawList) {
                out.add(resolveScopeVars(item, scope, depth + 1));
            }
            return out;
        }
        return node;
    }

    private static Map<String, List<Map<String, Object>>> parseHoistedArrays(String prefixWindow) {
        Map<String, List<Map<String, Object>>> map = new HashMap<>();
        Matcher m = HOISTED_ARRAY_ENTRY.matcher(prefixWindow);
        while (m.find()) {
            String varName = m.group(1);
            String objText = m.group(3);
            try {
                Map<String, Object> parsed = Json.asMap(Json.parseJsLiteral(objText));
                if (parsed.containsKey("file")) {
                    map.computeIfAbsent(varName, k -> new ArrayList<>()).add(parsed);
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    public List<Map<String, Object>> nextEpisodeSchedule(String query) throws IOException, InterruptedException {
        String url = ANIMESCHEDULE_BASE + "/api/v3/anime?q=" + HttpSupport.urlEncode(query == null ? "" : query.trim());
        String raw = HttpSupport.httpGetText(url, HttpSupport.BROWSER_UA, ANIMESCHEDULE_BASE + "/", ANIMESCHEDULE_BASE, Duration.ofSeconds(12));
        Map<String, Object> parsed = Json.asMap(Json.parse(raw));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object itemObj : Json.asList(parsed.get("anime"))) {
            Map<String, Object> item = Json.asMap(itemObj);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", Json.str(item, "id"));
            entry.put("title", Json.str(item, "title"));
            entry.put("route", Json.str(item, "route"));
            entry.put("status", Json.str(item, "status"));
            entry.put("episodes", Json.numInt(item.get("episodes"), 0));
            entry.put("jpnTime", Json.str(item, "jpnTime"));
            entry.put("subTime", Json.str(item, "subTime"));
            entry.put("dubTime", Json.str(item, "dubTime"));
            entry.put("subExists", Json.boolVal(item.get("subExists"), false));
            entry.put("dubExists", Json.boolVal(item.get("dubExists"), false));
            String thumb = Json.str(item, "imageVersionRoute");
            if (!thumb.isEmpty()) {
                entry.put("imageUrl", "https://img.animeschedule.net/production/assets/public/img/" + thumb);
            }
            out.add(entry);
            if (out.size() >= 18) break;
        }
        return out;
    }

    /**
     * Executes the real ani-cli shell script in debug mode (ANI_CLI_PLAYER=debug ANI_CLI_MENU=cat)
     * when bash + ani-cli are present on the user's machine.
     */
    public Map<String, Object> resolveViaExternalCli(
            String query, int nth, String ep, String mode, String quality, Map<String, Object> env
    ) throws IOException, InterruptedException {
        String bash = Json.str(env, "bashPath");
        String script = Files.isRegularFile(vendoredScript) ? vendoredScript.toString() : Json.str(env, "systemAniCliPath");
        List<String> cmd = new ArrayList<>();
        if (!bash.isEmpty() && !script.isEmpty()) {
            cmd.add(bash);
            cmd.add(script);
        } else if (Json.boolVal(env.get("wslReady"), false)) {
            cmd.add("wsl");
            cmd.add("ani-cli");
        } else {
            throw new IOException("No bash/WSL environment available for external ani-cli");
        }
        cmd.add("-S");
        cmd.add(String.valueOf(Math.max(1, nth)));
        cmd.add("-e");
        cmd.add(ep);
        if (quality != null && !quality.isBlank()) {
            cmd.add("-q");
            cmd.add(quality);
        }
        if ("dub".equalsIgnoreCase(mode)) {
            cmd.add("--dub");
        }
        cmd.add(query);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("ANI_CLI_PLAYER", "debug");
        pb.environment().put("ANI_CLI_MENU", "cat");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output;
        try (InputStream in = p.getInputStream()) {
            output = new String(HttpSupport.readAll(in), StandardCharsets.UTF_8);
        }
        boolean finished = p.waitFor(25, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            throw new IOException("External ani-cli timed out");
        }
        if (p.exitValue() != 0 || !output.contains("Selected link:")) {
            throw new IOException("External ani-cli failed: " + output.trim());
        }
        return parseDebugOutput(output, ep, mode, quality);
    }

    private Map<String, Object> parseDebugOutput(String output, String ep, String mode, String quality) throws IOException {
        List<Map<String, Object>> streams = new ArrayList<>();
        List<Map<String, Object>> subs = new ArrayList<>();
        Set<String> seenSubs = new HashSet<>();

        String[] lines = output.replace("\r\n", "\n").split("\n");
        boolean inLinks = false;
        for (String line : lines) {
            if (line.startsWith("All links:")) { inLinks = true; continue; }
            if (line.startsWith("Selected link:")) { inLinks = false; continue; }
            if (inLinks && line.contains(">")) {
                String[] pipeParts = line.split("\\|", -1);
                String head = pipeParts[0];
                int gt = head.indexOf('>');
                if (gt < 0) continue;
                String[] meta = head.substring(0, gt).trim().split("\\s+", 2);
                String qLabel = meta.length > 0 ? meta[0] : "default";
                String srv = meta.length > 1 ? meta[1] : "ani-cli";
                String url = head.substring(gt + 1).trim();
                String refr = pipeParts.length > 1 ? pipeParts[1] : "";
                String orig = pipeParts.length > 2 ? pipeParts[2] : "";
                String hlsFlag = pipeParts.length > 3 ? pipeParts[3] : "1";
                String audio = pipeParts.length > 4 ? pipeParts[4] : "";
                String sub = pipeParts.length > 5 ? pipeParts[5] : "";

                boolean isHls = "1".equals(hlsFlag) || url.contains(".m3u8");
                String tok = HttpSupport.registerProxyTarget(url, refr, orig, isHls, false);
                String proxyUrl = (isHls ? "/api/proxy/m3u8?t=" : "/api/proxy/asset?t=") + tok;
                streams.add(buildStreamEntry("ani-cli", srv, qLabel, parseHeight(qLabel), isHls ? "hls" : "mp4", proxyUrl, url, refr, orig, audio));
                if (!sub.isEmpty() && seenSubs.add(sub)) {
                    String sTok = HttpSupport.registerProxyTarget(sub, refr, orig, false, true);
                    subs.add(Map.of("language", "en", "label", "English", "proxyUrl", "/api/proxy/asset?t=" + sTok, "directUrl", sub, "isDefault", true));
                }
            }
        }
        if (streams.isEmpty()) throw new IOException("No stream URLs returned by ani-cli debug output");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("episode", ep);
        out.put("mode", "dub".equalsIgnoreCase(mode) ? "dub" : "sub");
        out.put("availableModes", List.of("sub", "dub"));
        out.put("selected", selectPreferredQuality(streams, quality));
        out.put("streams", streams);
        out.put("subtitles", subs);
        return out;
    }

    public Map<String, Object> launchExternalPlayer(Map<String, Object> body, Map<String, Object> config) throws IOException {
        Map<String, Object> env = detectEnvironment(config);
        String playerPref = Json.str(body, "player");
        String mpv = Json.str(env, "mpvPath");
        String vlc = Json.str(env, "vlcPath");

        String videoUrl = Json.str(body, "directUrl");
        String title = Json.str(body, "title");
        String referer = Json.str(body, "referer");
        String origin = Json.str(body, "origin");
        String subUrl = Json.str(body, "subUrl");
        if (videoUrl.isEmpty()) throw new IllegalArgumentException("Missing directUrl");

        List<String> cmd = new ArrayList<>();
        if ("vlc".equalsIgnoreCase(playerPref) && !vlc.isEmpty()) {
            cmd.add(vlc);
            if (!referer.isEmpty()) cmd.add("--http-referrer=" + referer);
            cmd.add("--meta-title=" + title);
            if (!subUrl.isEmpty()) cmd.add(":input-slave=" + subUrl);
            cmd.add(videoUrl);
        } else if (!mpv.isEmpty()) {
            cmd.add(mpv);
            if (!referer.isEmpty()) cmd.add("--referrer=" + referer);
            if (!origin.isEmpty()) cmd.add("--http-header-fields=Origin: " + origin);
            if (!subUrl.isEmpty()) cmd.add("--sub-file=" + subUrl);
            if (!title.isEmpty()) cmd.add("--force-media-title=" + title);
            cmd.add(videoUrl);
        } else {
            throw new IllegalStateException("External player executable was not detected on this system. Configure a player path in Settings or watch in the built-in player.");
        }

        new ProcessBuilder(cmd).start();
        return Map.of("launched", true, "command", String.join(" ", cmd));
    }

    public static String buildCliCommand(String title, String ep, String mode, String quality, int searchIndex) {
        StringBuilder sb = new StringBuilder("ani-cli");
        if (searchIndex > 0) sb.append(" -S ").append(searchIndex);
        if (ep != null && !ep.isBlank()) sb.append(" -e ").append(ep);
        if (quality != null && !quality.isBlank() && !"best".equalsIgnoreCase(quality)) {
            sb.append(" -q ").append(quality.replaceAll("\\s*\\(.*\\)", ""));
        }
        if ("dub".equalsIgnoreCase(mode)) sb.append(" --dub");
        if (title != null && !title.isBlank()) {
            sb.append(" \"").append(title.replace("\"", "\\\"")).append("\"");
        }
        return sb.toString();
    }

    private static int findBalancedEnd(String src, int openPos, char openCh, char closeCh) {
        if (openPos < 0 || openPos >= src.length() || src.charAt(openPos) != openCh) return -1;
        int depth = 0;
        boolean inQuote = false;
        char quoteCh = 0;
        for (int i = openPos; i < src.length(); i++) {
            char c = src.charAt(i);
            if (inQuote) {
                if (c == '\\') { i++; continue; }
                if (c == quoteCh) inQuote = false;
            } else {
                if (c == '"' || c == '\'') { inQuote = true; quoteCh = c; }
                else if (c == openCh) depth++;
                else if (c == closeCh) {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    private static String extractBalanced(String src, int openPos, char openCh, char closeCh) {
        int end = findBalancedEnd(src, openPos, openCh, closeCh);
        return end >= openPos ? src.substring(openPos, end + 1) : null;
    }

    private static String firstListStr(Object obj) {
        List<Object> list = Json.asList(obj);
        return list.isEmpty() ? "" : Json.str(list.get(0));
    }

    private static int parseHeight(String q) {
        if (q == null) return 0;
        Matcher m = Pattern.compile("(\\d{3,4})").matcher(q);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static String findOnPath(String exe) {
        String path = System.getenv("PATH");
        if (path == null) return "";
        for (String dir : path.split(Pattern.quote(File.pathSeparator))) {
            if (dir.isBlank()) continue;
            Path p = Paths.get(dir, exe);
            if (Files.isRegularFile(p)) return p.toString();
        }
        return "";
    }

    private static String firstExisting(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank() && !c.startsWith("null") && Files.isRegularFile(Paths.get(c))) {
                return c;
            }
        }
        return "";
    }

    private static boolean checkWslReady() {
        Boolean cached = cachedWslReady;
        if (cached != null) return cached;
        try {
            Process p = new ProcessBuilder("wsl", "-l", "-q").redirectErrorStream(true).start();
            byte[] out;
            try (InputStream in = p.getInputStream()) {
                out = HttpSupport.readAll(in);
            }
            boolean done = p.waitFor(2, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); cachedWslReady = false; return false; }
            if (p.exitValue() != 0) { cachedWslReady = false; return false; }
            String txt = new String(out, StandardCharsets.UTF_16LE).replace("\0", "").trim();
            boolean ready = !txt.isEmpty() && !txt.contains("Usage:");
            cachedWslReady = ready;
            return ready;
        } catch (Exception e) {
            cachedWslReady = false;
            return false;
        }
    }
}
