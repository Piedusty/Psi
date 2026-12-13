package app.psi.reader;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached AniList GraphQL client for rich anime/manga/manhwa discovery,
 * cover/banner art, synopsis, and cross-media adaptation relations.
 */
public final class AniListClient {
    private static final String ENDPOINT = "https://graphql.anilist.co";
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;

    private record CacheEntry(long expiresAt, Object value) {}
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> trending(String type, String sort, int page, int perPage, String country)
            throws IOException, InterruptedException {
        String key = "trend|" + type + "|" + sort + "|" + page + "|" + perPage + "|" + country;
        Object cached = getCached(key);
        if (cached != null) return (List<Map<String, Object>>) cached;

        String countryArg = (country != null && !country.isBlank()) ? ", countryOfOrigin: \"" + country + "\"" : "";
        String gql = """
            query ($page: Int, $perPage: Int, $type: MediaType, $sort: [MediaSort]) {
              Page(page: $page, perPage: $perPage) {
                media(type: $type, sort: $sort, isAdult: false%s) {
                  id
                  idMal
                  title { english romaji native }
                  coverImage { extraLarge large color }
                  bannerImage
                  format
                  status
                  episodes
                  chapters
                  averageScore
                  seasonYear
                  countryOfOrigin
                  genres
                  description(asHtml: false)
                }
              }
            }
            """.formatted(countryArg);

        Map<String, Object> vars = Map.of(
            "page", page,
            "perPage", perPage,
            "type", type,
            "sort", List.of(sort)
        );
        Map<String, Object> res = query(gql, vars);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Object obj : Json.asList(Json.path(res, "data", "Page", "media"))) {
            list.add(normalizeMedia(Json.asMap(obj)));
        }
        cache.put(key, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, list));
        return list;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> detail(int id) throws IOException, InterruptedException {
        String key = "detail|" + id;
        Object cached = getCached(key);
        if (cached != null) return (Map<String, Object>) cached;

        String gql = """
            query ($id: Int) {
              Media(id: $id) {
                id
                idMal
                type
                title { english romaji native }
                coverImage { extraLarge large color }
                bannerImage
                format
                status
                episodes
                chapters
                duration
                averageScore
                popularity
                season
                seasonYear
                countryOfOrigin
                genres
                studios(isMain: true) { nodes { name } }
                nextAiringEpisode { episode timeUntilAiring airingAt }
                description(asHtml: false)
                relations {
                  edges {
                    relationType
                    node {
                      id
                      type
                      format
                      status
                      countryOfOrigin
                      title { english romaji }
                      coverImage { large }
                    }
                  }
                }
              }
            }
            """;
        Map<String, Object> res = query(gql, Map.of("id", id));
        Map<String, Object> raw = Json.asMap(Json.path(res, "data", "Media"));
        if (raw.isEmpty()) return Map.of();

        Map<String, Object> out = normalizeMedia(raw);
        List<String> studios = new ArrayList<>();
        for (Object st : Json.asList(Json.path(raw, "studios", "nodes"))) {
            String n = Json.str(Json.asMap(st), "name");
            if (!n.isEmpty()) studios.add(n);
        }
        out.put("studios", studios);
        out.put("nextAiringEpisode", raw.get("nextAiringEpisode"));

        List<Map<String, Object>> rels = new ArrayList<>();
        for (Object eObj : Json.asList(Json.path(raw, "relations", "edges"))) {
            Map<String, Object> edge = Json.asMap(eObj);
            Map<String, Object> node = Json.asMap(edge.get("node"));
            String relType = Json.str(edge, "relationType");
            if ("ADAPTATION".equals(relType) || "SOURCE".equals(relType) || "SEQUEL".equals(relType) || "PREQUEL".equals(relType)) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("relationType", relType);
                r.put("id", Json.numInt(node.get("id"), 0));
                r.put("type", Json.str(node, "type"));
                r.put("format", Json.str(node, "format"));
                r.put("status", Json.str(node, "status"));
                r.put("countryOfOrigin", Json.str(node, "countryOfOrigin"));
                Map<String, Object> t = Json.asMap(node.get("title"));
                r.put("title", !Json.str(t, "english").isEmpty() ? Json.str(t, "english") : Json.str(t, "romaji"));
                r.put("coverUrl", Json.str(Json.asMap(node.get("coverImage")), "large"));
                rels.add(r);
            }
        }
        out.put("relations", rels);
        cache.put(key, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> findAnimeAdaptationByTitle(String title) throws IOException, InterruptedException {
        if (title == null || title.isBlank()) return Map.of();
        String key = "adaptTitle|" + title.toLowerCase(Locale.ROOT).trim();
        Object cached = getCached(key);
        if (cached != null) return (Map<String, Object>) cached;

        String gql = """
            query ($search: String) {
              Media(search: $search, type: MANGA) {
                id
                title { english romaji }
                relations {
                  edges {
                    relationType
                    node {
                      id
                      type
                      format
                      status
                      title { english romaji }
                      coverImage { large }
                    }
                  }
                }
              }
            }
            """;
        Map<String, Object> res = query(gql, Map.of("search", title.trim()));
        Map<String, Object> media = Json.asMap(Json.path(res, "data", "Media"));
        Map<String, Object> out = new LinkedHashMap<>();
        if (!media.isEmpty()) {
            List<Map<String, Object>> rels = new ArrayList<>();
            for (Object eObj : Json.asList(Json.path(media, "relations", "edges"))) {
                Map<String, Object> edge = Json.asMap(eObj);
                Map<String, Object> node = Json.asMap(edge.get("node"));
                String relType = Json.str(edge, "relationType");
                if (("ADAPTATION".equals(relType) || "SOURCE".equals(relType))
                        && "ANIME".equalsIgnoreCase(Json.str(node, "type"))) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("relationType", relType);
                    r.put("id", Json.numInt(node.get("id"), 0));
                    r.put("type", "ANIME");
                    r.put("format", Json.str(node, "format"));
                    r.put("status", Json.str(node, "status"));
                    Map<String, Object> t = Json.asMap(node.get("title"));
                    r.put("title", !Json.str(t, "english").isEmpty() ? Json.str(t, "english") : Json.str(t, "romaji"));
                    r.put("coverUrl", Json.str(Json.asMap(node.get("coverImage")), "large"));
                    rels.add(r);
                }
            }
            out.put("relations", rels);
        }
        cache.put(key, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> suggestAnime(String search, int limit) throws IOException, InterruptedException {
        String clean = search == null ? "" : search.trim();
        if (clean.isEmpty()) return List.of();
        int safeLimit = Math.max(1, Math.min(limit, 12));
        String key = "suggest|ANIME|" + clean.toLowerCase(Locale.ROOT) + "|" + safeLimit;
        Object cached = getCached(key);
        if (cached != null) return (List<Map<String, Object>>) cached;

        String gql = """
            query ($search: String, $perPage: Int) {
              Page(page: 1, perPage: $perPage) {
                media(search: $search, type: ANIME, sort: [SEARCH_MATCH, POPULARITY_DESC], isAdult: false) {
                  id
                  idMal
                  type
                  format
                  status
                  episodes
                  averageScore
                  seasonYear
                  countryOfOrigin
                  title { romaji english native }
                  coverImage { extraLarge large color }
                }
              }
            }
            """;
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("search", clean);
        vars.put("perPage", safeLimit);

        Map<String, Object> root = query(gql, vars);
        Map<String, Object> data = Json.asMap(root.get("data"));
        Map<String, Object> pageData = Json.asMap(data.get("Page"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : Json.asList(pageData.get("media"))) {
            Map<String, Object> norm = normalizeMedia(Json.asMap(item));
            norm.put("mediaType", "anime");
            out.add(norm);
        }
        cache.put(key, new CacheEntry(System.currentTimeMillis() + 2 * 60 * 1000L, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> weeklySchedule(long startEpochSec, long endEpochSec)
            throws IOException, InterruptedException {
        long s = Math.max(0L, startEpochSec);
        long e = Math.max(s + 3600L, endEpochSec);
        // Bucket key by hour-boundary range for high cache hit rate
        String cacheKey = "weekSched|" + (s / 3600L) + "|" + (e / 3600L);
        Object cached = getCached(cacheKey);
        if (cached != null) return (List<Map<String, Object>>) cached;

        String gql = """
            query ($page: Int, $s: Int, $e: Int) {
              Page(page: $page, perPage: 50) {
                pageInfo { hasNextPage }
                airingSchedules(airingAt_greater: $s, airingAt_lesser: $e, sort: TIME) {
                  id
                  episode
                  airingAt
                  timeUntilAiring
                  media {
                    id
                    idMal
                    isAdult
                    format
                    episodes
                    averageScore
                    title { english romaji native }
                    coverImage { large color }
                  }
                }
              }
            }
            """;

        List<Map<String, Object>> all = new ArrayList<>();
        Map<String, Object> pg1 = query(gql, Map.of("page", 1, "s", (int) s, "e", (int) e));
        Map<String, Object> pageObj1 = Json.asMap(Json.path(pg1, "data", "Page"));
        appendScheduleEntries(all, pageObj1);
        boolean hasNext = Json.boolVal(Json.path(pageObj1, "pageInfo", "hasNextPage"), false);
        if (hasNext) {
            var f2 = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return query(gql, Map.of("page", 2, "s", (int) s, "e", (int) e)); }
                catch (Exception ex) { return Map.<String, Object>of(); }
            });
            var f3 = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return query(gql, Map.of("page", 3, "s", (int) s, "e", (int) e)); }
                catch (Exception ex) { return Map.<String, Object>of(); }
            });
            Map<String, Object> pageObj2 = Json.asMap(Json.path(f2.join(), "data", "Page"));
            appendScheduleEntries(all, pageObj2);
            if (Json.boolVal(Json.path(pageObj2, "pageInfo", "hasNextPage"), false)) {
                Map<String, Object> pageObj3 = Json.asMap(Json.path(f3.join(), "data", "Page"));
                appendScheduleEntries(all, pageObj3);
            }
        }
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, all));
        return all;
    }

    private static void appendScheduleEntries(List<Map<String, Object>> dest, Map<String, Object> pageObj) {
        for (Object itemObj : Json.asList(pageObj.get("airingSchedules"))) {
            Map<String, Object> sc = Json.asMap(itemObj);
            Map<String, Object> media = Json.asMap(sc.get("media"));
            if (media.isEmpty() || Boolean.TRUE.equals(media.get("isAdult"))) continue;
            dest.add(normalizeScheduleEntry(sc, media));
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> upcomingCountdowns(int limit) throws IOException, InterruptedException {
        int safeLim = Math.max(4, Math.min(limit, 36));
        String cacheKey = "upcoming|" + safeLim;
        Object cached = getCached(cacheKey);
        if (cached != null) return (List<Map<String, Object>>) cached;

        long nowSec = System.currentTimeMillis() / 1000L;
        long endSec = nowSec + 7L * 86400L;
        String gql = """
            query ($s: Int, $e: Int, $perPage: Int) {
              Page(page: 1, perPage: $perPage) {
                airingSchedules(airingAt_greater: $s, airingAt_lesser: $e, sort: TIME) {
                  id
                  episode
                  airingAt
                  timeUntilAiring
                  media {
                    id
                    idMal
                    isAdult
                    format
                    episodes
                    averageScore
                    title { english romaji native }
                    coverImage { large color }
                  }
                }
              }
            }
            """;
        Map<String, Object> res = query(gql, Map.of("s", (int) nowSec, "e", (int) endSec, "perPage", 36));
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Integer> seenAnime = new HashSet<>();
        for (Object itemObj : Json.asList(Json.path(res, "data", "Page", "airingSchedules"))) {
            Map<String, Object> sc = Json.asMap(itemObj);
            Map<String, Object> media = Json.asMap(sc.get("media"));
            if (media.isEmpty() || Boolean.TRUE.equals(media.get("isAdult"))) continue;
            int alId = Json.numInt(media.get("id"), 0);
            if (alId > 0 && !seenAnime.add(alId)) continue;
            out.add(normalizeScheduleEntry(sc, media));
            if (out.size() >= safeLim) break;
        }
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + 2 * 60 * 1000L, out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> searchSchedule(String query) throws IOException, InterruptedException {
        String clean = query == null ? "" : query.trim();
        if (clean.isEmpty()) return upcomingCountdowns(24);
        String cacheKey = "searchSched|" + clean.toLowerCase(Locale.ROOT);
        Object cached = getCached(cacheKey);
        if (cached != null) return (List<Map<String, Object>>) cached;

        String gql = """
            query ($search: String) {
              Page(page: 1, perPage: 16) {
                media(search: $search, type: ANIME, sort: [SEARCH_MATCH, POPULARITY_DESC], isAdult: false) {
                  id
                  idMal
                  format
                  status
                  episodes
                  averageScore
                  title { english romaji native }
                  coverImage { large color }
                  nextAiringEpisode { episode airingAt timeUntilAiring }
                }
              }
            }
            """;
        Map<String, Object> res = query(gql, Map.of("search", clean));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object mObj : Json.asList(Json.path(res, "data", "Page", "media"))) {
            Map<String, Object> m = Json.asMap(mObj);
            Map<String, Object> nextEp = Json.asMap(m.get("nextAiringEpisode"));
            if (nextEp.isEmpty()) continue;
            out.add(normalizeScheduleEntry(nextEp, m));
        }
        out.sort(Comparator.comparingLong(a -> Json.numLong(a.get("airingAt"), Long.MAX_VALUE)));
        cache.put(cacheKey, new CacheEntry(System.currentTimeMillis() + 3 * 60 * 1000L, out));
        return out;
    }

    private static Map<String, Object> normalizeScheduleEntry(Map<String, Object> sched, Map<String, Object> media) {
        Map<String, Object> titleMap = Json.asMap(media.get("title"));
        String eng = Json.str(titleMap, "english");
        String rom = Json.str(titleMap, "romaji");
        String nat = Json.str(titleMap, "native");
        String display = !eng.isEmpty() ? eng : (!rom.isEmpty() ? rom : nat);
        long airingAt = Json.numLong(sched.get("airingAt"), 0L);
        String iso = airingAt > 0 ? java.time.Instant.ofEpochSecond(airingAt).toString() : "";

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("anilistId", Json.numInt(media.get("id"), 0));
        entry.put("malId", Json.numInt(media.get("idMal"), 0));
        entry.put("mediaType", "anime");
        entry.put("title", display);
        entry.put("romajiTitle", rom);
        entry.put("format", Json.str(media, "format").isEmpty() ? "TV" : Json.str(media, "format"));
        entry.put("episode", Json.numInt(sched.get("episode"), 1));
        entry.put("episodes", Json.numInt(media.get("episodes"), 0));
        entry.put("averageScore", Json.numInt(media.get("averageScore"), 0));
        entry.put("airingAt", airingAt);
        entry.put("airingIso", iso);
        entry.put("subTime", iso);
        entry.put("jpnTime", iso);
        entry.put("timeUntilAiring", Json.numLong(sched.get("timeUntilAiring"), 0L));
        entry.put("coverUrl", Json.str(Json.asMap(media.get("coverImage")), "large"));
        entry.put("imageUrl", Json.str(Json.asMap(media.get("coverImage")), "large"));
        entry.put("status", "Airing");
        entry.put("subExists", true);
        return entry;
    }

    private Map<String, Object> query(String gql, Map<String, Object> vars) throws IOException, InterruptedException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", gql);
        payload.put("variables", vars);
        String raw = HttpSupport.httpPostJson(ENDPOINT, Json.stringify(payload), Duration.ofSeconds(15));
        return Json.asMap(Json.parse(raw));
    }

    private static Map<String, Object> normalizeMedia(Map<String, Object> m) {
        Map<String, Object> titleMap = Json.asMap(m.get("title"));
        String english = Json.str(titleMap, "english");
        String romaji = Json.str(titleMap, "romaji");
        String nativeTitle = Json.str(titleMap, "native");
        String display = !english.isEmpty() ? english : (!romaji.isEmpty() ? romaji : nativeTitle);

        Map<String, Object> cover = Json.asMap(m.get("coverImage"));
        String coverUrl = !Json.str(cover, "extraLarge").isEmpty() ? Json.str(cover, "extraLarge") : Json.str(cover, "large");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("anilistId", Json.numInt(m.get("id"), 0));
        out.put("malId", Json.numInt(m.get("idMal"), 0));
        out.put("aniListType", Json.str(m, "type"));
        out.put("title", display);
        out.put("romajiTitle", romaji);
        out.put("nativeTitle", nativeTitle);
        out.put("coverUrl", coverUrl);
        out.put("coverColor", Json.str(cover, "color"));
        out.put("bannerUrl", Json.str(m, "bannerImage"));
        out.put("format", Json.str(m, "format"));
        out.put("status", Json.str(m, "status"));
        out.put("episodeCount", Json.numInt(m.get("episodes"), 0));
        out.put("chapterCount", Json.numInt(m.get("chapters"), 0));
        out.put("averageScore", Json.numInt(m.get("averageScore"), 0));
        out.put("seasonYear", Json.numInt(m.get("seasonYear"), 0));
        out.put("countryOfOrigin", Json.str(m, "countryOfOrigin"));
        out.put("genres", Json.asList(m.get("genres")));
        out.put("description", cleanHtml(Json.str(m, "description")));
        return out;
    }

    private static String cleanHtml(String s) {
        return s.replaceAll("<br\\s*/?>", "\n").replaceAll("<[^>]+>", "").trim();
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
