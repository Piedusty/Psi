package app.psi.reader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;

/**
 * External tracker & cloud backup integration for Psi:
 *  - AniList GraphQL (Bearer token / OAuth implicit / OAuth code, 2-way list sync + auto-push)
 *  - MyAnimeList API v2 (PKCE plain OAuth2 + Bearer token, 2-way list sync + PUT progress/status)
 *  - Google Account + Drive appDataFolder encrypted-transport JSON sync
 */
public final class TrackerClient {
    private static final String AL_GRAPHQL = "https://graphql.anilist.co";
    private static final String AL_TOKEN_URL = "https://anilist.co/api/v2/oauth/token";
    private static final String MAL_AUTH_URL = "https://myanimelist.net/v1/oauth2/authorize";
    private static final String MAL_TOKEN_URL = "https://myanimelist.net/v1/oauth2/token";
    private static final String MAL_API = "https://api.myanimelist.net/v2";
    private static final String GOOGLE_USERINFO = "https://www.googleapis.com/oauth2/v3/userinfo";
    private static final String GOOGLE_DRIVE_FILES = "https://www.googleapis.com/drive/v3/files";
    private static final String GOOGLE_DRIVE_UPLOAD = "https://www.googleapis.com/upload/drive/v3/files";
    private static final String PKCE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";
    private static final SecureRandom RNG = new SecureRandom();

    private final Path trackerFile;

    public TrackerClient(Path projectRoot) throws IOException {
        Path dataDir = projectRoot.resolve("data");
        Files.createDirectories(dataDir);
        this.trackerFile = dataDir.resolve("trackers.json");
        if (!Files.exists(trackerFile)) {
            HttpSupport.writeUtf8(trackerFile, "{}");
        }
    }

    private synchronized Map<String, Object> loadRaw() {
        try {
            return new LinkedHashMap<>(Json.asMap(Json.parse(HttpSupport.readUtf8(trackerFile))));
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private synchronized void saveRaw(Map<String, Object> root) throws IOException {
        HttpSupport.writeUtf8(trackerFile, Json.stringify(root));
    }

    public synchronized Map<String, Object> getPublicStatus() {
        Map<String, Object> raw = loadRaw();
        Map<String, Object> out = new LinkedHashMap<>();
        for (String svc : List.of("anilist", "mal", "google")) {
            Map<String, Object> s = Json.asMap(raw.get(svc));
            String token = Json.str(s, "token");
            Map<String, Object> pub = new LinkedHashMap<>();
            pub.put("connected", !token.isEmpty());
            pub.put("username", Json.str(s, "username"));
            pub.put("name", Json.str(s, "name"));
            pub.put("email", Json.str(s, "email"));
            pub.put("avatar", Json.str(s, "avatar"));
            pub.put("userId", Json.numInt(s.get("userId"), 0));
            pub.put("hasClientId", !Json.str(s, "clientId").isEmpty());
            pub.put("clientId", Json.str(s, "clientId"));
            pub.put("updatedAt", Json.numLong(s.get("updatedAt"), 0L));
            pub.put("lastSyncAt", Json.numLong(s.get("lastSyncAt"), 0L));
            out.put(svc, pub);
        }
        return out;
    }

    public synchronized Map<String, Object> disconnect(String service) throws IOException {
        String svc = service == null ? "" : service.trim().toLowerCase(Locale.ROOT);
        Map<String, Object> raw = loadRaw();
        raw.remove(svc);
        saveRaw(raw);
        return getPublicStatus();
    }

    // ---------- AniList Account & Sync ----------

    public synchronized Map<String, Object> connectAniListToken(String accessToken) throws IOException {
        String clean = stripBearer(accessToken);
        if (clean.isEmpty()) throw new IllegalArgumentException("Missing AniList access token");

        String q = """
            query {
              Viewer {
                id
                name
                avatar { medium large }
              }
            }
            """;
        Map<String, Object> res = postAniList(q, Map.of(), clean);
        Map<String, Object> viewer = Json.asMap(Json.path(res, "data", "Viewer"));
        if (viewer.isEmpty()) {
            throw new IOException("AniList rejected the token or Viewer was empty");
        }

        Map<String, Object> raw = loadRaw();
        Map<String, Object> al = new LinkedHashMap<>(Json.asMap(raw.get("anilist")));
        al.put("token", clean);
        al.put("userId", Json.numInt(viewer.get("id"), 0));
        al.put("username", Json.str(viewer, "name"));
        String av = Json.str(Json.asMap(viewer.get("avatar")), "medium");
        if (av.isEmpty()) av = Json.str(Json.asMap(viewer.get("avatar")), "large");
        al.put("avatar", av);
        al.put("updatedAt", System.currentTimeMillis());
        raw.put("anilist", al);
        saveRaw(raw);
        return getPublicStatus();
    }

    public Map<String, Object> connectAniListCode(String clientId, String clientSecret, String code, String redirectUri)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("grant_type", "authorization_code");
        body.put("client_id", clientId.trim());
        body.put("client_secret", clientSecret.trim());
        body.put("redirect_uri", redirectUri.trim());
        body.put("code", code.trim());

        HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
            "POST",
            AL_TOKEN_URL,
            Map.of("Content-Type", "application/json", "Accept", "application/json"),
            Json.stringify(body).getBytes(StandardCharsets.UTF_8),
            Duration.ofSeconds(12)
        );
        if (resp.status() >= 400) {
            throw new IOException("AniList OAuth error HTTP " + resp.status() + ": " + resp.body());
        }
        String tok = Json.str(Json.asMap(Json.parse(resp.body())), "access_token");
        return connectAniListToken(tok);
    }

    public void pushAniListEntry(int mediaId, String localStatus, int progress, double score, String notes)
            throws IOException {
        if (mediaId <= 0) return;
        Map<String, Object> al = Json.asMap(loadRaw().get("anilist"));
        String token = Json.str(al, "token");
        if (token.isEmpty()) return;

        String alStatus = toAniListStatus(localStatus);
        String gql = """
            mutation ($mediaId: Int, $status: MediaListStatus, $progress: Int, $scoreRaw: Int, $notes: String) {
              SaveMediaListEntry(mediaId: $mediaId, status: $status, progress: $progress, scoreRaw: $scoreRaw, notes: $notes) {
                id
                mediaId
                status
                progress
              }
            }
            """;
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("mediaId", mediaId);
        if (!alStatus.isEmpty()) vars.put("status", alStatus);
        if (progress >= 0) vars.put("progress", progress);
        if (score > 0) vars.put("scoreRaw", (int) Math.round(Math.min(10.0, score) * 10.0));
        if (notes != null && !notes.isBlank()) vars.put("notes", notes);
        postAniList(gql, vars, token);
    }

    public Map<String, Object> pullAniList(LibraryStore store) throws IOException {
        Map<String, Object> raw = loadRaw();
        Map<String, Object> al = new LinkedHashMap<>(Json.asMap(raw.get("anilist")));
        String token = Json.str(al, "token");
        int userId = Json.numInt(al.get("userId"), 0);
        if (token.isEmpty() || userId <= 0) {
            throw new IllegalStateException("AniList account is not connected");
        }

        String gql = """
            query ($userId: Int, $type: MediaType) {
              MediaListCollection(userId: $userId, type: $type) {
                lists {
                  status
                  entries {
                    mediaId
                    status
                    progress
                    score(format: POINT_10_DECIMAL)
                    notes
                    updatedAt
                    media {
                      id
                      idMal
                      type
                      format
                      countryOfOrigin
                      episodes
                      chapters
                      title { english romaji }
                      coverImage { large }
                    }
                  }
                }
              }
            }
            """;

        List<Map<String, Object>> imported = new ArrayList<>();
        for (String type : List.of("ANIME", "MANGA")) {
            Map<String, Object> res = postAniList(gql, Map.of("userId", userId, "type", type), token);
            for (Object listObj : Json.asList(Json.path(res, "data", "MediaListCollection", "lists"))) {
                Map<String, Object> listMap = Json.asMap(listObj);
                for (Object entObj : Json.asList(listMap.get("entries"))) {
                    Map<String, Object> ent = Json.asMap(entObj);
                    Map<String, Object> media = Json.asMap(ent.get("media"));
                    int mediaId = Json.numInt(media.get("id"), Json.numInt(ent.get("mediaId"), 0));
                    if (mediaId <= 0) continue;

                    String country = Json.str(media, "countryOfOrigin");
                    String mediaType = "ANIME".equals(type)
                        ? "anime"
                        : ("KR".equalsIgnoreCase(country) ? "manhwa" : ("CN".equalsIgnoreCase(country) ? "manhua" : "manga"));
                    Map<String, Object> titles = Json.asMap(media.get("title"));
                    String title = !Json.str(titles, "english").isEmpty() ? Json.str(titles, "english") : Json.str(titles, "romaji");
                    String status = fromAniListStatus(Json.str(ent, "status"), "ANIME".equals(type));

                    Map<String, Object> tr = new LinkedHashMap<>();
                    tr.put("key", "anime".equals(mediaType) ? ("anime:" + mediaId) : (mediaType + ":al:" + mediaId));
                    tr.put("mediaType", mediaType);
                    tr.put("anilistId", mediaId);
                    tr.put("malId", Json.numInt(media.get("idMal"), 0));
                    tr.put("title", title);
                    tr.put("coverUrl", Json.str(Json.asMap(media.get("coverImage")), "large"));
                    tr.put("status", status);
                    tr.put("progress", Json.numInt(ent.get("progress"), 0));
                    tr.put("totalCount", "ANIME".equals(type) ? Json.numInt(media.get("episodes"), 0) : Json.numInt(media.get("chapters"), 0));
                    tr.put("score", Json.numDouble(ent.get("score"), 0.0));
                    tr.put("notes", Json.str(ent, "notes"));
                    long updSec = Json.numLong(ent.get("updatedAt"), 0L);
                    tr.put("updatedAt", updSec > 0 ? updSec * 1000L : System.currentTimeMillis());
                    tr.put("sourceTracker", "anilist");
                    imported.add(tr);
                }
            }
        }

        int mergedCount = store.mergeTrackedList(imported);
        al.put("lastSyncAt", System.currentTimeMillis());
        raw.put("anilist", al);
        saveRaw(raw);
        return Map.of("ok", true, "service", "anilist", "syncedCount", mergedCount, "status", getPublicStatus(), "library", store.loadLibrary());
    }

    // ---------- MyAnimeList API v2 ----------

    public synchronized Map<String, Object> startMalOAuth(String clientId, String redirectUri) throws IOException {
        String cleanClientId = clientId == null ? "" : clientId.trim();
        if (cleanClientId.isEmpty()) throw new IllegalArgumentException("MyAnimeList Client ID is required");

        String verifier = randomPkce(64);
        Map<String, Object> raw = loadRaw();
        Map<String, Object> mal = new LinkedHashMap<>(Json.asMap(raw.get("mal")));
        mal.put("clientId", cleanClientId);
        mal.put("pendingVerifier", verifier);
        mal.put("redirectUri", redirectUri == null ? "" : redirectUri.trim());
        raw.put("mal", mal);
        saveRaw(raw);

        String authUrl = MAL_AUTH_URL
            + "?response_type=code"
            + "&client_id=" + HttpSupport.urlEncode(cleanClientId)
            + "&code_challenge=" + HttpSupport.urlEncode(verifier)
            + "&code_challenge_method=plain"
            + (redirectUri != null && !redirectUri.isBlank() ? "&redirect_uri=" + HttpSupport.urlEncode(redirectUri.trim()) : "");
        return Map.of("authUrl", authUrl, "clientId", cleanClientId);
    }

    public synchronized Map<String, Object> finishMalOAuth(String codeOrUrl, String redirectUriOverride) throws IOException {
        Map<String, Object> raw = loadRaw();
        Map<String, Object> mal = Json.asMap(raw.get("mal"));
        String clientId = Json.str(mal, "clientId");
        String verifier = Json.str(mal, "pendingVerifier");
        String redirectUri = (redirectUriOverride != null && !redirectUriOverride.isBlank())
            ? redirectUriOverride.trim()
            : Json.str(mal, "redirectUri");
        if (clientId.isEmpty() || verifier.isEmpty()) {
            throw new IllegalStateException("Start MyAnimeList OAuth first so Client ID & PKCE verifier are initialized");
        }
        String cleanCode = extractOAuthCode(codeOrUrl);
        if (cleanCode.isEmpty()) throw new IllegalArgumentException("Missing MyAnimeList authorization code");

        String form = "client_id=" + HttpSupport.urlEncode(clientId)
            + "&code=" + HttpSupport.urlEncode(cleanCode)
            + "&code_verifier=" + HttpSupport.urlEncode(verifier)
            + "&grant_type=authorization_code"
            + (redirectUri.isEmpty() ? "" : "&redirect_uri=" + HttpSupport.urlEncode(redirectUri));

        HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
            "POST",
            MAL_TOKEN_URL,
            Map.of("Content-Type", "application/x-www-form-urlencoded", "Accept", "application/json"),
            form.getBytes(StandardCharsets.UTF_8),
            Duration.ofSeconds(12)
        );
        if (resp.status() >= 400) {
            throw new IOException("MAL token error HTTP " + resp.status() + ": " + resp.body());
        }
        Map<String, Object> tokJson = Json.asMap(Json.parse(resp.body()));
        return saveAndVerifyMalToken(
            Json.str(tokJson, "access_token"),
            Json.str(tokJson, "refresh_token"),
            Json.numLong(tokJson.get("expires_in"), 3600L)
        );
    }

    public synchronized Map<String, Object> connectMalToken(String accessToken) throws IOException {
        return saveAndVerifyMalToken(stripBearer(accessToken), "", 0L);
    }

    private synchronized Map<String, Object> saveAndVerifyMalToken(String token, String refreshToken, long expiresInSec)
            throws IOException {
        if (token.isEmpty()) throw new IllegalArgumentException("Missing MyAnimeList access token");
        HttpSupport.HttpResponseData meResp = HttpSupport.httpRequest(
            "GET",
            MAL_API + "/users/@me?fields=anime_statistics",
            Map.of("Authorization", "Bearer " + token),
            null,
            Duration.ofSeconds(10)
        );
        if (meResp.status() >= 400) {
            throw new IOException("MyAnimeList auth check failed HTTP " + meResp.status() + ": " + meResp.body());
        }
        Map<String, Object> user = Json.asMap(Json.parse(meResp.body()));
        Map<String, Object> raw = loadRaw();
        Map<String, Object> mal = new LinkedHashMap<>(Json.asMap(raw.get("mal")));
        mal.put("token", token);
        if (!refreshToken.isEmpty()) mal.put("refreshToken", refreshToken);
        if (expiresInSec > 0) mal.put("expiresAt", System.currentTimeMillis() + expiresInSec * 1000L);
        mal.put("userId", Json.numInt(user.get("id"), 0));
        mal.put("username", Json.str(user, "name"));
        mal.put("avatar", Json.str(user, "picture"));
        mal.remove("pendingVerifier");
        mal.put("updatedAt", System.currentTimeMillis());
        raw.put("mal", mal);
        saveRaw(raw);
        return getPublicStatus();
    }

    public void pushMalEntry(int malId, String mediaType, String localStatus, int progress, int score) throws IOException {
        if (malId <= 0) return;
        String token = ensureFreshMalToken();
        if (token.isEmpty()) return;

        boolean isAnime = "anime".equalsIgnoreCase(mediaType);
        String malStatus = toMalStatus(localStatus, isAnime);
        StringBuilder form = new StringBuilder();
        if (!malStatus.isEmpty()) {
            form.append("status=").append(HttpSupport.urlEncode(malStatus));
        }
        if (progress >= 0) {
            if (!form.isEmpty()) form.append('&');
            form.append(isAnime ? "num_watched_episodes=" : "num_chapters_read=").append(progress);
        }
        if (score >= 0 && score <= 10) {
            if (!form.isEmpty()) form.append('&');
            form.append("score=").append(score);
        }
        if (form.isEmpty()) return;

        String url = MAL_API + (isAnime ? "/anime/" : "/manga/") + malId + "/my_list_status";
        HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
            "PUT",
            url,
            Map.of("Authorization", "Bearer " + token, "Content-Type", "application/x-www-form-urlencoded"),
            form.toString().getBytes(StandardCharsets.UTF_8),
            Duration.ofSeconds(10)
        );
        if (resp.status() >= 400) {
            throw new IOException("MAL update failed HTTP " + resp.status() + ": " + resp.body());
        }
    }

    public Map<String, Object> pullMal(LibraryStore store) throws IOException {
        String token = ensureFreshMalToken();
        if (token.isEmpty()) throw new IllegalStateException("MyAnimeList account is not connected");

        List<Map<String, Object>> imported = new ArrayList<>();
        for (boolean isAnime : new boolean[]{true, false}) {
            String endpoint = isAnime
                ? (MAL_API + "/users/@me/animelist?fields=list_status,num_episodes,media_type&limit=100")
                : (MAL_API + "/users/@me/mangalist?fields=list_status,num_chapters,media_type&limit=100");
            HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
                "GET", endpoint, Map.of("Authorization", "Bearer " + token), null, Duration.ofSeconds(12)
            );
            if (resp.status() >= 400) {
                throw new IOException("MAL list fetch failed HTTP " + resp.status() + ": " + resp.body());
            }
            Map<String, Object> json = Json.asMap(Json.parse(resp.body()));
            for (Object dObj : Json.asList(json.get("data"))) {
                Map<String, Object> row = Json.asMap(dObj);
                Map<String, Object> node = Json.asMap(row.get("node"));
                Map<String, Object> st = Json.asMap(row.get("list_status"));
                int malId = Json.numInt(node.get("id"), 0);
                if (malId <= 0) continue;

                String malMediaType = Json.str(node, "media_type").toLowerCase(Locale.ROOT);
                String mediaType = isAnime ? "anime" : ("manhwa".equals(malMediaType) ? "manhwa" : ("manhua".equals(malMediaType) ? "manhua" : "manga"));
                String pic = Json.str(Json.asMap(node.get("main_picture")), "large");
                if (pic.isEmpty()) pic = Json.str(Json.asMap(node.get("main_picture")), "medium");

                Map<String, Object> tr = new LinkedHashMap<>();
                tr.put("key", (isAnime ? "anime:mal:" : mediaType + ":mal:") + malId);
                tr.put("mediaType", mediaType);
                tr.put("malId", malId);
                tr.put("title", Json.str(node, "title"));
                tr.put("coverUrl", pic);
                tr.put("status", fromMalStatus(Json.str(st, "status"), isAnime));
                tr.put("progress", Json.numInt(isAnime ? st.get("num_watched_episodes") : st.get("num_chapters_read"), 0));
                tr.put("totalCount", Json.numInt(isAnime ? node.get("num_episodes") : node.get("num_chapters"), 0));
                tr.put("score", Json.numInt(st.get("score"), 0));
                tr.put("updatedAt", System.currentTimeMillis());
                tr.put("sourceTracker", "mal");
                imported.add(tr);
            }
        }

        int mergedCount = store.mergeTrackedList(imported);
        Map<String, Object> raw = loadRaw();
        Map<String, Object> mal = new LinkedHashMap<>(Json.asMap(raw.get("mal")));
        mal.put("lastSyncAt", System.currentTimeMillis());
        raw.put("mal", mal);
        saveRaw(raw);
        return Map.of("ok", true, "service", "mal", "syncedCount", mergedCount, "status", getPublicStatus(), "library", store.loadLibrary());
    }

    private synchronized String ensureFreshMalToken() {
        Map<String, Object> raw = loadRaw();
        Map<String, Object> mal = Json.asMap(raw.get("mal"));
        String tok = Json.str(mal, "token");
        long exp = Json.numLong(mal.get("expiresAt"), 0L);
        String refresh = Json.str(mal, "refreshToken");
        String clientId = Json.str(mal, "clientId");
        if (!tok.isEmpty() && (exp <= 0L || System.currentTimeMillis() < exp - 60_000L || refresh.isEmpty() || clientId.isEmpty())) {
            return tok;
        }
        if (refresh.isEmpty() || clientId.isEmpty()) return tok;
        try {
            String form = "client_id=" + HttpSupport.urlEncode(clientId)
                + "&grant_type=refresh_token&refresh_token=" + HttpSupport.urlEncode(refresh);
            HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
                "POST", MAL_TOKEN_URL, Map.of("Content-Type", "application/x-www-form-urlencoded"),
                form.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(10)
            );
            if (resp.status() < 400) {
                Map<String, Object> tj = Json.asMap(Json.parse(resp.body()));
                String nextTok = Json.str(tj, "access_token");
                if (!nextTok.isEmpty()) {
                    Map<String, Object> updated = new LinkedHashMap<>(mal);
                    updated.put("token", nextTok);
                    if (!Json.str(tj, "refresh_token").isEmpty()) updated.put("refreshToken", Json.str(tj, "refresh_token"));
                    updated.put("expiresAt", System.currentTimeMillis() + Json.numLong(tj.get("expires_in"), 3600L) * 1000L);
                    raw.put("mal", updated);
                    saveRaw(raw);
                    return nextTok;
                }
            }
        } catch (Exception ignored) {}
        return tok;
    }

    // ---------- Google Account & Drive AppData Sync ----------

    public synchronized Map<String, Object> connectGoogleToken(String accessToken) throws IOException {
        String clean = stripBearer(accessToken);
        if (clean.isEmpty()) throw new IllegalArgumentException("Missing Google OAuth access token");

        HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
            "GET", GOOGLE_USERINFO, Map.of("Authorization", "Bearer " + clean), null, Duration.ofSeconds(10)
        );
        if (resp.status() >= 400) {
            throw new IOException("Google account verification failed HTTP " + resp.status() + ": " + resp.body());
        }
        Map<String, Object> info = Json.asMap(Json.parse(resp.body()));
        Map<String, Object> raw = loadRaw();
        Map<String, Object> g = new LinkedHashMap<>(Json.asMap(raw.get("google")));
        g.put("token", clean);
        g.put("email", Json.str(info, "email"));
        g.put("name", Json.str(info, "name"));
        g.put("username", Json.str(info, "email"));
        g.put("avatar", Json.str(info, "picture"));
        g.put("updatedAt", System.currentTimeMillis());
        raw.put("google", g);
        saveRaw(raw);
        return getPublicStatus();
    }

    public Map<String, Object> syncGoogleDrive(LibraryStore store, String mode) throws IOException {
        Map<String, Object> raw = loadRaw();
        Map<String, Object> g = new LinkedHashMap<>(Json.asMap(raw.get("google")));
        String token = Json.str(g, "token");
        if (token.isEmpty()) throw new IllegalStateException("Google account is not connected");

        String listUrl = GOOGLE_DRIVE_FILES
            + "?spaces=appDataFolder&fields=files(id,name,modifiedTime)&q="
            + HttpSupport.urlEncode("name='psi-library-backup.json' and trashed=false");
        HttpSupport.HttpResponseData listResp = HttpSupport.httpRequest(
            "GET", listUrl, Map.of("Authorization", "Bearer " + token), null, Duration.ofSeconds(12)
        );
        if (listResp.status() >= 400) {
            throw new IOException("Google Drive API HTTP " + listResp.status() + ": " + listResp.body());
        }
        List<Object> files = Json.asList(Json.asMap(Json.parse(listResp.body())).get("files"));
        String fileId = files.isEmpty() ? "" : Json.str(Json.asMap(files.get(0)), "id");

        String cleanMode = mode == null ? "sync" : mode.trim().toLowerCase(Locale.ROOT);
        if (!fileId.isEmpty() && ("pull".equals(cleanMode) || "sync".equals(cleanMode))) {
            HttpSupport.HttpResponseData dl = HttpSupport.httpRequest(
                "GET", GOOGLE_DRIVE_FILES + "/" + fileId + "?alt=media",
                Map.of("Authorization", "Bearer " + token), null, Duration.ofSeconds(15)
            );
            if (dl.status() < 400 && !dl.body().isBlank()) {
                Map<String, Object> remote = Json.asMap(Json.parse(dl.body()));
                if (!remote.isEmpty()) {
                    store.importBackup(remote, !"replace".equals(cleanMode));
                }
            }
        }

        if ("push".equals(cleanMode) || "sync".equals(cleanMode)) {
            String backupJson = Json.stringify(store.exportBackup());
            String boundary = "PsiDriveBoundary" + System.currentTimeMillis();
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("name", "psi-library-backup.json");
            if (fileId.isEmpty()) meta.put("parents", List.of("appDataFolder"));

            String partBody = "--" + boundary + "\r\n"
                + "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                + Json.stringify(meta) + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                + backupJson + "\r\n"
                + "--" + boundary + "--";

            String upUrl = fileId.isEmpty()
                ? (GOOGLE_DRIVE_UPLOAD + "?uploadType=multipart")
                : (GOOGLE_DRIVE_UPLOAD + "/" + fileId + "?uploadType=multipart");
            Map<String, String> upHeaders = new LinkedHashMap<>();
            upHeaders.put("Authorization", "Bearer " + token);
            upHeaders.put("Content-Type", "multipart/related; boundary=" + boundary);
            if (!fileId.isEmpty()) upHeaders.put("X-HTTP-Method-Override", "PATCH");
            HttpSupport.HttpResponseData up = HttpSupport.httpRequest(
                "POST",
                upUrl,
                upHeaders,
                partBody.getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(15)
            );
            if (up.status() >= 400) {
                throw new IOException("Google Drive upload HTTP " + up.status() + ": " + up.body());
            }
        }

        g.put("lastSyncAt", System.currentTimeMillis());
        raw.put("google", g);
        saveRaw(raw);
        return Map.of("ok", true, "service", "google", "fileId", fileId, "status", getPublicStatus(), "library", store.loadLibrary());
    }

    // ---------- Shared Status Mapping & Helpers ----------

    public void pushAsyncToConnectedTrackers(
            AniListClient aniList,
            Map<String, Object> item
    ) {
        Map<String, Object> raw = loadRaw();
        boolean hasAl = !Json.str(Json.asMap(raw.get("anilist")), "token").isEmpty();
        boolean hasMal = !Json.str(Json.asMap(raw.get("mal")), "token").isEmpty();
        if (!hasAl && !hasMal) return;

        int alId = Json.numInt(item.get("anilistId"), 0);
        int malId = Json.numInt(item.get("malId"), 0);
        String mediaType = Json.str(item, "mediaType");
        String status = Json.str(item, "status");
        int progress = Json.numInt(item.get("progress"), -1);
        double score = Json.numDouble(item.get("score"), 0.0);
        String notes = Json.str(item, "notes");

        if (hasMal && malId <= 0 && alId > 0) {
            try {
                Map<String, Object> alDet = aniList.detail(alId);
                malId = Json.numInt(alDet.get("malId"), 0);
            } catch (Exception ignored) {}
        }

        if (hasAl && alId > 0) {
            try { pushAniListEntry(alId, status, progress, score, notes); } catch (Exception ignored) {}
        }
        if (hasMal && malId > 0) {
            try { pushMalEntry(malId, mediaType, status, progress, (int) Math.round(score)); } catch (Exception ignored) {}
        }
    }

    private static Map<String, Object> postAniList(String gql, Map<String, Object> vars, String token) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", gql);
        body.put("variables", vars);
        HttpSupport.HttpResponseData resp = HttpSupport.httpRequest(
            "POST",
            AL_GRAPHQL,
            Map.of("Authorization", "Bearer " + token, "Content-Type", "application/json", "Accept", "application/json"),
            Json.stringify(body).getBytes(StandardCharsets.UTF_8),
            Duration.ofSeconds(12)
        );
        if (resp.status() >= 400) {
            throw new IOException("AniList API HTTP " + resp.status() + ": " + resp.body());
        }
        Map<String, Object> parsed = Json.asMap(Json.parse(resp.body()));
        List<Object> errs = Json.asList(parsed.get("errors"));
        if (!errs.isEmpty()) {
            throw new IOException("AniList GraphQL error: " + Json.str(Json.asMap(errs.get(0)), "message"));
        }
        return parsed;
    }

    private static String toAniListStatus(String s) {
        if (s == null) return "";
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "watching", "reading", "current" -> "CURRENT";
            case "plan_to_watch", "plan_to_read", "planning" -> "PLANNING";
            case "completed" -> "COMPLETED";
            case "on_hold", "paused" -> "PAUSED";
            case "dropped" -> "DROPPED";
            default -> "";
        };
    }

    private static String fromAniListStatus(String s, boolean anime) {
        if (s == null) return anime ? "watching" : "reading";
        return switch (s.trim().toUpperCase(Locale.ROOT)) {
            case "CURRENT", "REPEATING" -> anime ? "watching" : "reading";
            case "PLANNING" -> anime ? "plan_to_watch" : "plan_to_read";
            case "COMPLETED" -> "completed";
            case "PAUSED" -> "on_hold";
            case "DROPPED" -> "dropped";
            default -> anime ? "watching" : "reading";
        };
    }

    private static String toMalStatus(String s, boolean anime) {
        if (s == null) return "";
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "watching", "reading", "current" -> anime ? "watching" : "reading";
            case "plan_to_watch", "plan_to_read", "planning" -> anime ? "plan_to_watch" : "plan_to_read";
            case "completed" -> "completed";
            case "on_hold", "paused" -> "on_hold";
            case "dropped" -> "dropped";
            default -> "";
        };
    }

    private static String fromMalStatus(String s, boolean anime) {
        if (s == null) return anime ? "watching" : "reading";
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "watching", "reading" -> anime ? "watching" : "reading";
            case "plan_to_watch", "plan_to_read" -> anime ? "plan_to_watch" : "plan_to_read";
            case "completed" -> "completed";
            case "on_hold" -> "on_hold";
            case "dropped" -> "dropped";
            default -> anime ? "watching" : "reading";
        };
    }

    private static String stripBearer(String tok) {
        if (tok == null) return "";
        String t = tok.trim();
        if (t.toLowerCase(Locale.ROOT).startsWith("bearer ")) t = t.substring(7).trim();
        // Support pasting full redirect URL containing #access_token=...
        int hashTok = t.indexOf("access_token=");
        if (hashTok >= 0) {
            t = t.substring(hashTok + "access_token=".length());
            int amp = t.indexOf('&');
            if (amp >= 0) t = t.substring(0, amp);
        }
        return t;
    }

    private static String extractOAuthCode(String input) {
        if (input == null) return "";
        String t = input.trim();
        int idx = t.indexOf("code=");
        if (idx >= 0) {
            t = t.substring(idx + 5);
            int amp = t.indexOf('&');
            if (amp >= 0) t = t.substring(0, amp);
        }
        return HttpSupport.urlDecode(t);
    }

    private static String randomPkce(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(PKCE_CHARS.charAt(RNG.nextInt(PKCE_CHARS.length())));
        }
        return sb.toString();
    }
}
