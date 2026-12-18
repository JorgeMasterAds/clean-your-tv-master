package io.cleanyourtv.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Home screen picks ("This morning / afternoon / tonight"): what's trending this week plus recent releases, only from
 * the streaming apps installed on the TV (Netflix, Prime Video, Disney+, Max, Apple TV, Hulu, Paramount+, Peacock,
 * Globoplay...), via TMDB (an open movie database that knows what streams where in each country). Three per hour.
 * "Watch" opens the service's app.
 *
 * Each person uses their own free TMDB key (config.properties "tmdb_key", built into the app). It never goes to the log.
 */
final class Recs {
    static final class Pick {
        int id;
        String kind;            // "movie" or "tv"
        String title, backdrop, meta = "", app, pkg;
        String overview = "";   // the synopsis, in the TV's language (shown when the title is focused)
        String backdropB;       // a second picture of the title (image B), shown every other 10 minutes for variety
        boolean detailed;
        String trailer;         // YouTube id of the trailer (the "Trailers" category opens it in SmartTube)
        String imdb, video;     // Stremio library ids (continue watching opens the exact episode)
        boolean cont;           // from the Stremio library ("Continue watching"), shown first
        float progress;         // how far in (0..1), for the bar under the title
        boolean localized;      // the title reads in the TV's language (not saved: it only orders a fresh list)
        boolean watchable = true; // false when a movie is still only in cinemas (no streaming/digital/physical release)
    }

    interface Listener { void onRecs(); }

    private static final String API = "https://api.themoviedb.org/3";
    private static final String IMAGES = "https://image.tmdb.org/t/p/original";
    private static final long LIST_EVERY = 6 * 3600_000L;
    /** Bump when what is saved for each title changes (the saved list is discarded and fetched again). */
    private static final int CACHE_VERSION = 6;
    private static final int MANHA = 0, TARDE = 1, NOITE = 2;
    static final String[] PERIOD_LABEL = {"PARA ESTA MANHÃ", "PARA ESTA TARDE", "PARA ESTA NOITE"};
    static final String[] PERIOD_LABEL_RU = {"ЭТИМ УТРОМ", "СЕГОДНЯ ДНЁМ", "СЕГОДНЯ ВЕЧЕРОМ"};
    static final String[] PERIOD_LABEL_EN = {"THIS MORNING", "THIS AFTERNOON", "TONIGHT"};
    static final String[] PERIOD_LABEL_ES = {"PARA ESTA MAÑANA", "PARA ESTA TARDE", "PARA ESTA NOCHE"};
    static final String[] PERIOD_LABEL_DE = {"HEUTE MORGEN", "HEUTE NACHMITTAG", "HEUTE ABEND"};
    static final String[] PERIOD_LABEL_FR = {"CE MATIN", "CET APRÈS-MIDI", "CE SOIR"};
    static final String[] PERIOD_LABEL_TR = {"BU SABAH", "BU ÖĞLEDEN SONRA", "BU AKŞAM"};
    static final String[] PERIOD_LABEL_HE = {"הבוקר", "אחר הצהריים", "הערב"};
    /** Service name on TMDB (part of the name, lowercase) → TV app (HomeApps key, package). */
    private static final String[][] SERVICES = {
        {"netflix", "netflix", "com.netflix.ninja"},
        {"prime video", "prime", "com.amazon.amazonvideo.livingroom"},
        {"disney", "disney", "com.disney.disneyplus"},
        {"hulu", "hulu", "com.hulu.livingroomplus"},
        {"paramount", "paramount", "com.cbs.ott"},
        {"peacock", "peacock", "com.peacocktv.peacockandroid"},
        {"globoplay", "globoplay", "com.globo.globotv"},
        {"max", "max", "com.wbd.stream"},
        {"max", "max", "com.hbo.hbonow"},
        {"apple tv", "appletv", "com.apple.atve.androidtv.appletv"},
    };
    private static final Map<String, String> SERVICE_NAME = new HashMap<>();
    static {
        SERVICE_NAME.put("netflix", "Netflix");
        SERVICE_NAME.put("prime", "Prime Video");
        SERVICE_NAME.put("disney", "Disney+");
        SERVICE_NAME.put("hulu", "Hulu");
        SERVICE_NAME.put("paramount", "Paramount+");
        SERVICE_NAME.put("peacock", "Peacock");
        SERVICE_NAME.put("globoplay", "Globoplay");
        SERVICE_NAME.put("max", "Max");
        SERVICE_NAME.put("appletv", "Apple TV");
    }
    private static Recs instance;

    /** Lets go of the pictures not on screen, only where the recommendations were loaded (the home's process). */
    static synchronized void trimLoaded() {
        if (instance != null) instance.trim();
    }

    static synchronized Recs get(Context c) {
        if (instance == null) instance = new Recs(c.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final SharedPreferences cache;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    // Categories load on their own threads: a list never waits behind the hourly picks or another list.
    private final ExecutorService catIo = Executors.newFixedThreadPool(2);
    /** Backdrops get their own two workers: a photo never waits behind details or lists. */
    private final ExecutorService photoIo = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    // This hour's, built and ready to draw, in the order they were last drawn: the one unused longest goes first.
    private final Map<String, Backdrop> images = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, Long> imageFailedAt = new HashMap<>();   // a photo that failed waits 10 min (guarded by images)
    private final java.util.Set<String> pending = new java.util.HashSet<>();
    private final java.util.Set<String> asked = new java.util.HashSet<>();   // details(): once per pick and list
    private volatile List<Pick> picks = new ArrayList<>();
    private volatile boolean picksKids;   // `picks` was made for a kid profile
    private volatile int period = -1;
    private volatile long listAt;
    private volatile boolean fetching;
    private volatile String error = "";
    private volatile boolean light;     // light design: builds only the cards (all three tabs' cards fit in memory)
    private volatile long failedAt, keyStamp;
    private volatile String listLanguage = "";   // language used for the saved titles, genres and texts
    private volatile String listDay = "";        // YYYY-MM-DD when picks were last fetched (new day = fresh variety)

    private Recs(Context c) {
        context = c;
        cache = c.getSharedPreferences("recs", Context.MODE_PRIVATE);
        if (cache.getInt("version", 0) != CACHE_VERSION) cache.edit().clear().putInt("version", CACHE_VERSION).apply();
        categoryId = cache.getString("category", "trailers");
        boolean known = false;
        for (String[] cat : CATEGORIES) known |= cat[0].equals(categoryId);
        if (!known) categoryId = "trailers";
        try {
            String saved = cache.getString("picks", null);
            if (saved != null) picks = parse(new JSONArray(saved));
            String savedCont = cache.getString("cont", null);
            if (savedCont != null) {   // what was being watched, with synopses: shows at once on boot, before the network is up
                List<Pick> cont = parse(new JSONArray(savedCont));
                for (Pick p : cont) p.cont = true;
                continuing = cont;
            }
            period = cache.getInt("period", -1);
            listAt = cache.getLong("listAt", 0);
            listLanguage = cache.getString("language", cache.getBoolean("english", false) ? "en" : "pt");
            listDay = cache.getString("listDay", "");
            keyStamp = cache.getLong("keyStamp", 0);
        } catch (Exception ignored) {
        }
    }

    void addListener(Listener l) { if (!listeners.contains(l)) listeners.add(l); }
    void removeListener(Listener l) { listeners.remove(l); }

    static boolean hasKey(Context c) {
        return Tmdb.hasKey();
    }

    /** Last fetch, for the settings screen: {count, error, at}. Written by the home screen (another process). */
    static JSONObject status(Context c) {
        File f = new File(c.getFilesDir(), "recs-status.json");
        if (!f.exists() || !hasKey(c)) return new JSONObject();
        try (FileInputStream in = new FileInputStream(f)) {
            return new JSONObject(read(in));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void writeStatus() {
        try (FileOutputStream out = new FileOutputStream(new File(context.getFilesDir(), "recs-status.json"))) {
            out.write(new JSONObject().put("count", picks.size()).put("error", error).put("at", System.currentTimeMillis())
                    .toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    String error() { return error; }

    static String periodLabel() {
        return (Ui.he ? PERIOD_LABEL_HE : Ui.ru ? PERIOD_LABEL_RU : Ui.es ? PERIOD_LABEL_ES : Ui.de ? PERIOD_LABEL_DE : Ui.fr ? PERIOD_LABEL_FR : Ui.tur ? PERIOD_LABEL_TR : Ui.en ? PERIOD_LABEL_EN : PERIOD_LABEL)
                [period(System.currentTimeMillis())];
    }

    private static int period(long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return hour >= 5 && hour < 12 ? MANHA : hour >= 12 && hour < 18 ? TARDE : NOITE;
    }

    /** This hour's picks (the first is the featured one; the arrows switch to the others). */
    List<Pick> now() {
        return now(null);
    }

    /** This hour's 3, movies only ("movie") or shows only ("tv"); null = both (the home screen tabs). */
    List<Pick> now(String kind) {
        List<Pick> all = all(kind);
        return all.size() > 3 ? new ArrayList<>(all.subList(0, 3)) : all;
    }

    /**
     * Every pick for a home screen tab, starting with this hour's three: the cards page through them three at a time.
     * The same rotation as before, carried on to the end of the list.
     */
    List<Pick> all(String kind) {
        List<Pick> list = new ArrayList<>();
        if (!hasKey(context)) return list;    // no TMDB key: no recommendations
        if ("cont".equals(kind)) return new ArrayList<>(continuing);   // the Continue tab: up to 5, from Stremio
        if ("cat".equals(kind)) return category(category());           // the category picked in the selector
        if (picksKids != Prefs.kidsMode()) return list;   // the list on hand is the other profile's: never shown (a kid profile waits for its own)
        Map<String, Boolean> have = new HashMap<>();   // one look per app, not per title (this runs every 15 s)
        for (Pick p : picks) {
            if ((kind == null || kind.equals(p.kind))
                    && (!p.detailed || (p.pkg != null && have.computeIfAbsent(p.pkg, this::installed)))
                    && !Tmdb.isSeen(context, p.kind, p.id)) list.add(p);   // app missing or already seen: skip
        }
        if (list.isEmpty()) return list;
        long hour = System.currentTimeMillis() / 3600_000L;
        // Three new ones per hour first, never two from the same franchise ("Law & Order" and "Law & Order: Special…").
        List<Pick> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // What you were watching in Stremio has its own tab (Continue): not repeated here.
        for (Pick p : continuing) seen.add(franchise(p.title));
        for (int i = 0; i < list.size(); i++) {
            Pick p = list.get((int) ((hour * 3 + i) % list.size()));
            if (seen.add(franchise(p.title))) out.add(p);
        }
        int cap = Prefs.perTab();   // 10 suggestions per tab (Settings › Tabs and Stremio)
        return out.size() > cap ? new ArrayList<>(out.subList(0, cap)) : out;
    }

    /** "Law & Order: Special Victims Unit" → "law & order" (what comes before ":" or " - "). */
    private static String franchise(String title) {
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
        int cut = t.indexOf(':');
        if (cut < 0) cut = t.indexOf(" - ");
        return (cut > 0 ? t.substring(0, cut) : t).trim();
    }

    // MARK: - Categories (the selector on the last tab, like Stremio's)

    /** id, name, movie query, show query (null = none). Queries go to /discover; "trending/..." to that list. */
    static final String[][] CATEGORIES = {
            {"trailers", "Trailers novos", "primary_release_date.gte=@+0&primary_release_date.lte=@+120&vote_count.gte=0", null},
            {"top10", "Top 10 hoje", "trending/all/day", null},
            {"popular", "Em alta na semana", "trending/all/week", null},
            {"netflix", "Em alta na Netflix", "with_watch_providers=8", "with_watch_providers=8"},
            {"prime", "Em alta no Prime Video", "with_watch_providers=119", "with_watch_providers=119"},
            {"disney", "Em alta no Disney+", "with_watch_providers=337", "with_watch_providers=337"},
            {"max", "Em alta na HBO Max", "with_watch_providers=1899", "with_watch_providers=1899"},
            {"new", "Novidades", "primary_release_date.gte=@-150&vote_count.gte=40", "first_air_date.gte=@-150&vote_count.gte=20"},
            {"rated8", "Nota 8+", "vote_average.gte=8&vote_count.gte=800", "vote_average.gte=8&vote_count.gte=400"},
            {"marvel", "Marvel", "with_companies=420", "with_companies=420|38679"},
            {"dc", "DC", "with_companies=128064|9993", "with_companies=128064|9993"},
            {"anime", "Anime", "with_genres=16&with_original_language=ja", "with_genres=16&with_original_language=ja"},
    };

    /**
     * Which tab the category row sits under: null = Explore (movies and shows), "movie" = Movies, "tv" = Shows. The
     * row then offers only the lists that have that type, and each list holds only that type.
     */
    private static volatile String categoryKind;
    static void setCategoryKind(String kind) { categoryKind = kind; }
    static String categoryKind() { return categoryKind; }

    /** The categories for the current tab (Shows has no "Trailers novos": those are movies coming to cinemas). */
    static String[][] categories() {
        String kind = categoryKind;
        String hidden = "," + Prefs.hiddenCategories() + ",";
        List<String[]> out = new ArrayList<>();
        for (String[] c : CATEGORIES) {
            if ("tv".equals(kind) && c[3] == null && !(c[2] != null && c[2].startsWith("trending/"))) continue;
            if (hidden.contains("," + c[0] + ",")) continue;   // turned off in Settings
            out.add(c);
        }
        if (out.isEmpty()) out.add(CATEGORIES[1]);   // never an empty row: Top 10 stays
        return out.toArray(new String[0][]);
    }

    /** Position of the current category in the tab's list (0 when the saved one is not in it). */
    static int categoryIndex() {
        String[][] all = categories();
        for (int i = 0; i < all.length; i++) if (all[i][0].equals(categoryId)) return i;
        return 0;
    }
    private static volatile String categoryId = "trailers";
    static String categoryId() { return category(); }

    /** The cache key of a category for the current tab: "top10", "top10@movie", "top10@tv". */
    private static String catKey(String id) {
        String kind = categoryKind;
        return kind == null ? id : id + "@" + kind;
    }
    private final Map<String, List<Pick>> categoryPicks = new HashMap<>();
    private final Map<String, Long> categoryAt = new HashMap<>();
    private final Map<String, String> categoryDay = new HashMap<>();
    private final java.util.Set<String> categoryLoading = new java.util.HashSet<>();
    private final java.util.Set<String> categoryFailed = new java.util.HashSet<>();

    /** The last try of this category failed (no connection to TMDB): Home says so instead of "loading" for ever. */
    boolean categoryFailed(String id) {
        String key = catKey(id);
        synchronized (categoryPicks) { return categoryFailed.contains(key) && !categoryPicks.containsKey(key); }
    }

    /** The category shown: the one picked, or the tab's first when the picked one has nothing of this type. */
    static String category() {
        return categories()[categoryIndex()][0];
    }

    static String categoryLabel() {
        return categories()[categoryIndex()][1];
    }

    /** Settings that change what a category holds (titles per tab, kids): every list is fetched again. */
    void clearCategories() {
        synchronized (categoryPicks) { categoryAt.clear(); }
        notifyListeners();
    }

    void setCategory(String id) {
        categoryId = id;
        cache.edit().putString("category", id).apply();
    }

    private static boolean has16(JSONArray g) {
        for (int i = 0; g != null && i < g.length(); i++) if (g.optInt(i) == 16) return true;
        return false;
    }

    /** The category's 10 titles (empty while they load: the listeners hear when they are ready). */
    List<Pick> category(String id) {
        String key = catKey(id), kind = categoryKind;
        synchronized (categoryPicks) {
            List<Pick> have = categoryPicks.get(key);
            Long at = categoryAt.get(key);
            String catDay = categoryDay.get(key);
            boolean stale = at == null || System.currentTimeMillis() - at > LIST_EVERY || !day(0).equals(catDay);
            if (stale && categoryLoading.add(key)) catIo.execute(() -> fetchCategory(id, kind, key));
            return have == null ? new ArrayList<>() : new ArrayList<>(have);
        }
    }

    /**
     * The YouTube id of the title's trailer: in the TV's language first (dubbed, then subtitled, then any trailer or
     * teaser), then in English (or null).
     */
    private String trailerOf(Pick p) {
        for (String l : new String[] {lang(), "en-US"}) {
            try {
                JSONArray v = get("/" + p.kind + "/" + p.id + "/videos?language=" + l).optJSONArray("results");
                String best = null;
                int bestScore = -1;
                for (int i = 0; v != null && i < v.length(); i++) {
                    JSONObject o = v.getJSONObject(i);
                    if (!"YouTube".equals(o.optString("site"))) continue;
                    String type = o.optString("type"), name = o.optString("name").toLowerCase(java.util.Locale.ROOT);
                    int score = "Trailer".equals(type) ? 2 : "Teaser".equals(type) ? 1 : -1;
                    if (score < 0) continue;
                    if (name.contains("dublad") || name.contains("dubbed")) score += 20;
                    else if (name.contains("legendad") || name.contains("subtitled")) score += 10;
                    if (score > bestScore) {
                        bestScore = score;
                        best = o.optString("key");
                    }
                }
                if (best != null) return best;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /**
     * The trailer of a title known by its IMDb id (what Stremio uses): TMDB finds the title, then the best trailer in
     * the TV's language (dubbed, then subtitled), else English. Returns {youtubeId, "pt"|"en"} or null. Off the main thread.
     */
    static String[] trailerForImdb(Context c, String imdb) {
        Recs r = get(c);
        try {
            JSONObject f = r.get("/find/" + imdb + "?external_source=imdb_id&language=" + lang());
            JSONArray m = f.optJSONArray("movie_results"), t = f.optJSONArray("tv_results");
            Pick p = new Pick();
            if (m != null && m.length() > 0) { p.id = m.getJSONObject(0).optInt("id"); p.kind = "movie"; }
            else if (t != null && t.length() > 0) { p.id = t.getJSONObject(0).optInt("id"); p.kind = "tv"; }
            else return null;
            // Same order as Home: the TV's language first. Says which language came back.
            for (String l : new String[] {lang(), "en-US"}) {
                JSONArray v = r.get("/" + p.kind + "/" + p.id + "/videos?language=" + l).optJSONArray("results");
                String best = null;
                int bestScore = -1;
                for (int i = 0; v != null && i < v.length(); i++) {
                    JSONObject o = v.getJSONObject(i);
                    if (!"YouTube".equals(o.optString("site"))) continue;
                    String type = o.optString("type"), name = o.optString("name").toLowerCase(java.util.Locale.ROOT);
                    int score = "Trailer".equals(type) ? 2 : "Teaser".equals(type) ? 1 : -1;
                    if (score < 0) continue;
                    if (name.contains("dublad") || name.contains("dubbed")) score += 20;
                    else if (name.contains("legendad") || name.contains("subtitled")) score += 10;
                    if (score > bestScore) { bestScore = score; best = o.optString("key"); }
                }
                if (best != null) return new String[] {best, l.equals("en-US") ? "en" : "pt"};
            }
        } catch (Exception e) {
            AppLog.w("trailer imdb: " + e.getMessage());
        }
        return null;
    }

    /** The trailer for a Home pick, looked up on the network: call it off the main thread. */
    static String trailerFor(Context c, Pick p) {
        if (p.trailer != null) return p.trailer;
        if (p.id == 0 || p.kind == null) return null;
        return get(c).trailerOf(p);
    }

    /** Fetches one category's list; kind null = movies and shows, "movie" or "tv" = only that type. */
    private void fetchCategory(String id, String only, String key) {
        String[] def = null;
        for (String[] c : CATEGORIES) if (c[0].equals(id)) def = c;
        try {
            if (def == null) return;
            boolean trailers = id.equals("trailers"), anime = id.equals("anime");
            List<JSONObject> found = new ArrayList<>();
            List<String> kinds = new ArrayList<>();
            String region = Tmdb.region();
            if (def[2] != null && def[2].startsWith("trending/")) {
                String path = only == null ? def[2] : def[2].replace("/all/", "/" + only + "/");
                JSONArray r = get("/" + path + "?language=" + lang()).getJSONArray("results");
                for (int i = 0; i < r.length(); i++) {
                    JSONObject o = r.getJSONObject(i);
                    String mt = o.optString("media_type");
                    if (mt.isEmpty() && only != null) mt = only;   // trending/movie and trending/tv may leave the type out
                    if ((mt.equals("movie") || mt.equals("tv")) && (only == null || only.equals(mt))) { found.add(o); kinds.add(mt); }
                }
            } else {
                for (int t = 0; t < 2; t++) {
                    String q = def[2 + t];
                    String kind = t == 0 ? "movie" : "tv";
                    if (q == null || (only != null && !only.equals(kind))) continue;
                    q = q.replace("@-150", day(-150)).replace("@+0", day(0)).replace("@+120", day(120));
                    String without = !Prefs.noKids() ? "10763,10764,10767" : anime ? "10751,10762" : "16,10751,10762,10763,10764,10767";
                    for (int no : blockedIds(kind)) if (!(anime && no == 16)) without += "," + no;   // genres blocked in Settings (one parameter: two made TMDB answer 400)
                    int maxPages = trailers ? 2 : 1;
                    for (int pg = 1; pg <= maxPages; pg++) {
                        String url = "/discover/" + kind + "?language=" + lang() + "&watch_region=" + region + "&include_adult=false&sort_by=popularity.desc"
                                + "&page=" + pg
                                + (q.contains("vote_count") ? "" : "&vote_count.gte=" + (kind.equals("movie") ? 150 : 60))
                                + "&without_genres=" + without
                                + (trailers || q.contains("release_date") || q.contains("air_date") ? "" : kind.equals("movie") ? "&primary_release_date.gte=2015-01-01" : "&first_air_date.gte=2018-01-01")   // a second date filter of the same name made TMDB answer 400 (Novidades)
                                + "&" + q.replace("|", "%7C");
                        JSONArray r = get(url).getJSONArray("results");
                        for (int i = 0; i < r.length(); i++) { found.add(r.getJSONObject(i)); kinds.add(kind); }
                    }
                }
            }
            // Movies and shows by popularity (for trailers, rotate daily among top candidates so they vary each day).
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < found.size(); i++) order.add(i);
            order.sort((a, b) -> Double.compare(found.get(b).optDouble("popularity"), found.get(a).optDouble("popularity")));
            if (trailers && order.size() > 1) {
                int pool = Math.min(order.size(), 28);
                java.util.Collections.shuffle(order.subList(0, pool), new java.util.Random(daySeed() ^ 0x54524149L));
            }
            List<Pick> out = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i : order) {
                if (out.size() >= Prefs.perTab()) break;
                JSONObject o = found.get(i);
                JSONArray g = o.optJSONArray("genre_ids");
                boolean kids = false;
                for (int j = 0; g != null && j < g.length(); j++) {
                    int gi = g.optInt(j);
                    kids |= Prefs.noKids() && (gi == 10751 || gi == 10762 || (gi == 16 && !anime));
                }
                if (kids || blocked(o, kinds.get(i))) continue;
                if (anime && !(o.optString("original_language").equals("ja") && has16(g))) continue;   // only real anime
                if (!trailers) {   // not out yet: only "Trailers novos" shows those (a Top 10 title must be watchable)
                    String when = o.optString("release_date", o.optString("first_air_date", ""));
                    if (when.length() == 10 && when.compareTo(day(0)) > 0) continue;
                }
                List<Pick> one = new ArrayList<>();
                add(one, o, kinds.get(i));
                if (one.isEmpty() || !seen.add(key(one.get(0)))) continue;
                Pick p = one.get(0);
                try {
                    fetchDetails(p);
                } catch (Exception e) {
                    continue;
                }
                if (!trailers && !p.watchable) continue;   // still only in cinemas: keep out of Top 10 / watchable lists
                if (trailers) {   // coming soon: the trailer plays in SmartTube (YouTube)
                    p.trailer = trailerOf(p);
                    if (p.trailer == null) continue;
                    String date = o.optString("release_date", "");
                    String when = date.length() == 10 ? date.substring(8, 10) + "/" + date.substring(5, 7) + "/" + date.substring(0, 4) : "";
                    p.meta = "Trailer" + (when.isEmpty() ? "" : " · estreia " + when);
                    p.pkg = DeepLinks.SMARTTUBE;
                    p.app = "SmartTube";
                } else if (p.pkg == null) {   // not on the TV's services: Stremio plays it
                    p.pkg = DeepLinks.STREMIO;
                    p.app = "Stremio";
                    p.meta = p.meta.isEmpty() ? "Stremio" : p.meta + " · Stremio";
                }
                out.add(p);
            }
            synchronized (categoryPicks) {
                categoryPicks.put(key, out);
                categoryFailed.remove(key);
                categoryAt.put(key, System.currentTimeMillis());
                categoryDay.put(key, day(0));
            }
            notifyListeners();
        } catch (Exception e) {
            AppLog.w("category " + id + ": " + e.getMessage());
            synchronized (categoryPicks) {
                categoryFailed.add(key);
                categoryAt.put(key, System.currentTimeMillis() - LIST_EVERY + 20_000L);   // again in 20 seconds
            }
            notifyListeners();
        } finally {
            synchronized (categoryPicks) { categoryLoading.remove(key); }
        }
    }

    /** Name of the service the pick is on ("Netflix"), or empty. */
    static String serviceName(Pick p) {
        return p == null || p.app == null ? "" : SERVICE_NAME.containsKey(p.app) ? SERVICE_NAME.get(p.app) : p.app;
    }

    /** The pick's ready backdrop (or null: builds it in the background and notifies when it's ready). */
    Backdrop backdrop(Pick p) {
        if (p == null || p.backdrop == null) return null;
        final String key = shown(p);      // the details may swap the image midway
        synchronized (images) {
            Backdrop b = images.get(key);
            if (b != null) return b;
            Long failed = imageFailedAt.get(key);
            if (failed != null && System.currentTimeMillis() - failed < 600_000L) return null;
            if (!pending.add(key)) return null;
        }
        photoIo.execute(() -> {
            try {
                loadImage(p, key);
            } finally {
                synchronized (images) { pending.remove(key); }
            }
        });
        return null;
    }

    private boolean hasImage(Pick p) {
        return p.backdrop != null && imageFile(p).exists();
    }

    private boolean imageCoolingDown(String path) {
        if (path == null) return true;
        synchronized (images) {
            Long failed = imageFailedAt.get(path);
            return failed != null && System.currentTimeMillis() - failed < 600_000L;
        }
    }

    private File imageFile(Pick p) {
        return imageFile(p.backdrop);
    }

    private File imageFile(String path) {
        return new File(new File(context.getCacheDir(), "recs"), path.replace("/", ""));
    }

    /** Image A or B: they take turns every 10 minutes, so the same title doesn't always come with the same picture. */
    static boolean altTurn() {
        return (System.currentTimeMillis() / 600_000L) % 2 == 1;
    }

    /** The picture to show now for this title: image B on its turn, when the title has one. */
    static String shown(Pick p) {
        String b = p.backdropB;
        return altTurn() && b != null && !b.isEmpty() ? b : p.backdrop;
    }

    /** With a key: fetches the list if stale or the time of day (morning/afternoon/night) changed; then the details. */
    // MARK: - Continue watching (the Stremio account's library)

    private volatile List<Pick> continuing = new ArrayList<>();
    private volatile long continueAt;

    /** The Stremio account linked with config.json's "stremio_auth" (empty when there is none). */
    private String stremioAuth() {
        return context.getSharedPreferences("stremio", Context.MODE_PRIVATE).getString("auth", "");
    }

    /**
     * What was being watched in Stremio, newest first: the library items with a position saved (or a series with an
     * episode under way), each matched to TMDB by its IMDb id so it gets a backdrop. Shown first on Home.
     */
    private void fetchContinue() {
        String auth = stremioAuth();
        if (auth.isEmpty()) { continuing = new ArrayList<>(); return; }
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("https://api.strem.io/api/datastoreGet").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            JSONObject body = new JSONObject().put("authKey", auth).put("collection", "libraryItem").put("ids", new JSONArray()).put("all", true);
            c.getOutputStream().write(body.toString().getBytes("UTF-8"));
            JSONArray items;
            try {
                items = new JSONObject(Tmdb.readAll(c.getInputStream())).optJSONArray("result");
            } finally {
                c.disconnect();
            }
            if (items == null) return;
            List<JSONObject> going = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i), st = it.optJSONObject("state");
                // Stremio keeps "removed + temp" items in its own Continue watching row: they count too.
                if ((it.optBoolean("removed") && !it.optBoolean("temp")) || st == null || !it.optString("_id").startsWith("tt")) continue;
                String type = it.optString("type");
                if (!type.equals("movie") && !type.equals("series")) continue;
                long d0 = st.optLong("duration"), o0 = st.optLong("timeOffset");
                // A trailer or a broken stream (under 5 min) and a finished movie are not "continue watching".
                if (d0 > 0 && d0 < 5 * 60_000L) continue;
                if (type.equals("movie") && (st.optInt("flaggedWatched") == 1 || (d0 > 0 && o0 > d0 * 0.92))) continue;
                boolean started = o0 > 0 || (type.equals("series") && !st.optString("video_id").isEmpty());
                if (started && !st.optString("lastWatched").isEmpty()) going.add(it);
            }
            going.sort((a, b) -> b.optJSONObject("state").optString("lastWatched").compareTo(a.optJSONObject("state").optString("lastWatched")));
            List<Pick> out = new ArrayList<>();
            for (JSONObject it : going) {
                if (out.size() >= 5) break;
                String imdb = it.optString("_id");
                boolean movie = it.optString("type").equals("movie");
                try {
                    JSONObject f = get("/find/" + imdb + "?external_source=imdb_id&language=" + lang());
                    JSONArray r = f.optJSONArray(movie ? "movie_results" : "tv_results");
                    if (r == null || r.length() == 0) continue;
                    List<Pick> one = new ArrayList<>();
                    add(one, r.getJSONObject(0), movie ? "movie" : "tv");
                    if (one.isEmpty()) continue;
                    Pick p = one.get(0);
                    JSONObject st = it.optJSONObject("state");
                    String ep = "";
                    String[] v = st.optString("video_id").split(":");
                    if (!movie && v.length == 3) ep = " · T" + v[1] + " E" + v[2];
                    long dur = st.optLong("duration"), off = st.optLong("timeOffset");
                    boolean done = dur > 0 && off > dur * 0.92;   // episode over: Stremio moves on to the next one
                    String left = done ? " · próximo episódio"
                            : dur > 0 && off > 0 ? " · " + timeLeft(Math.max(1, Math.round((dur - off) / 60000.0))) : "";
                    p.meta = (ep.isEmpty() ? "Filme" : "Série" + ep) + left;
                    p.progress = dur > 0 && !done ? Math.max(0, Math.min(1, off / (float) dur)) : 0;
                    p.imdb = imdb;
                    p.video = st.optString("video_id");
                    p.pkg = DeepLinks.STREMIO;
                    p.app = "Stremio";
                    // the synopsis and a second picture (image B), like every other title; the network is often not up
                    // yet when the TV has just turned on, so it tries a few times and otherwise keeps the saved synopsis
                    for (int tries = 0; tries < 3; tries++) {
                        try {
                            JSONObject d = get("/" + p.kind + "/" + p.id + "?language=" + lang()
                                    + "&append_to_response=images&include_image_language=null," + Ui.language + ",en");
                            p.overview = d.optString("overview", "").trim();
                            String[] best = bestBackdrops(d.optJSONObject("images"));
                            if (best[0] != null) p.backdrop = best[0];
                            p.backdropB = best[1];
                            break;
                        } catch (Exception e) {
                            AppLog.w("continue details: " + e.getMessage());
                            try { Thread.sleep(2000); } catch (InterruptedException ie) { break; }
                        }
                    }
                    if (p.overview.isEmpty()) {
                        for (Pick old : continuing) if (old.id == p.id && old.kind.equals(p.kind)) p.overview = old.overview;
                    }
                    p.detailed = true;
                    p.cont = true;
                    out.add(p);
                } catch (Exception ignored) {
                }
            }
            continuing = out;
            saveContinue(out);
            notifyListeners();
        } catch (Exception e) {
            AppLog.w("stremio library: " + e.getMessage());
            continueAt = System.currentTimeMillis() - 4 * 60_000L;   // offline just now: try again in a minute
        }
    }

    void refreshIfStale() {
        if (!hasKey(context)) return;
        long tick = System.currentTimeMillis();
        if (tick - continueAt > 5 * 60_000L || tick < continueAt) {
            continueAt = tick;
            io.execute(this::fetchContinue);
        }
        if (fetching) return;
        long now = System.currentTimeMillis();
        long stamp = sourceStamp();   // a new key, country or installed streaming-app set refetches
        boolean newKey = stamp != keyStamp;
        long sinceFail = now - failedAt;    // negative = the clock went back: don't wait
        if (!newKey && failedAt != 0 && sinceFail >= 0 && sinceFail < 10 * 60_000L) return;
        int p = period(now);
        boolean stale = newKey || p != period || now - listAt > LIST_EVERY || now < listAt || picks.isEmpty()
                || !listLanguage.equals(Ui.language) || !day(0).equals(listDay);
        boolean missing = false;
        for (Pick pick : wanted()) {
            missing |= !pick.detailed || (!hasImage(pick) && !imageCoolingDown(pick.backdrop));
        }
        if (!stale && !missing) return;
        keyStamp = stamp;
        fetching = true;
        io.execute(() -> {
            try {
                if (stale) fetchList(p);
                // One failing title doesn't stop the others; whatever has no app on the TV is not downloaded.
                int failures = 0, tried = 0;
                String last = "";
                for (Pick pick : wanted()) {
                    tried++;
                    try {
                        if (!pick.detailed) fetchDetails(pick);
                        if (pick.pkg != null && !imageCoolingDown(pick.backdrop)) {
                            try {
                                download(pick.backdrop);
                            } catch (IOException imgErr) {
                                synchronized (images) { imageFailedAt.put(pick.backdrop, System.currentTimeMillis()); }
                                throw imgErr;
                            }
                        }
                    } catch (Exception e) {
                        failures++;
                        last = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                }
                save();
                if (tried > 0 && failures == tried) throw new IOException(last);
                error = "";
                failedAt = 0;
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                failedAt = System.currentTimeMillis();
                AppLog.w("recommendations: " + error);
            } finally {
                fetching = false;
                writeStatus();
                notifyListeners();
            }
        });
    }

    /** Home screen design: the ready images are rebuilt for it (the light design uses cards, not the whole photo). */
    void setLight(boolean value) {
        if (value == light) return;
        light = value;
        synchronized (images) {
            images.clear();
        }
    }

    /**
     * Screensaver: the picks with an app on the TV and an image already on disk, starting with this hour's (the
     * featured one first), never two from the same franchise.
     */
    List<Pick> showcase() {
        List<Pick> out = new ArrayList<>();
        if (!hasKey(context)) return out;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Pick p : wanted()) if (hasImage(p) && seen.add(franchise(p.title))) out.add(p);
        Map<String, Boolean> have = new HashMap<>();
        for (Pick p : picks) {
            if (p.detailed && p.pkg != null && have.computeIfAbsent(p.pkg, this::installed) && hasImage(p)
                    && seen.add(franchise(p.title))) out.add(p);
        }
        return out;
    }

    /** The pick's original image if it's already on disk (the screensaver loads it in its own way), or null. */
    File readyImage(Pick p) {
        return hasImage(p) ? imageFile(p) : null;
    }

    /**
     * While the screensaver is showing: details and image for every pick in the list (not just this hour's), one at a
     * time in the background, so it has more photos. Not used otherwise.
     */
    void prefetchAll() {
        if (!hasKey(context) || fetching) return;
        long sinceFail = System.currentTimeMillis() - failedAt;
        if (failedAt != 0 && sinceFail >= 0 && sinceFail < 10 * 60_000L) return;
        List<Pick> todo = new ArrayList<>();
        for (Pick p : picks) if (!p.detailed || (p.pkg != null && !hasImage(p))) todo.add(p);
        if (todo.isEmpty()) return;
        fetching = true;
        io.execute(() -> {
            int failures = 0;
            String last = "";
            try {
                // One failing title (gone from TMDB, an image that won't download) doesn't stop the others.
                for (Pick p : todo) {
                    try {
                        if (!p.detailed) fetchDetails(p);
                        if (p.pkg != null) download(p.backdrop);
                    } catch (Exception e) {
                        failures++;
                        last = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                }
                save();
                if (failures == todo.size()) {
                    error = last;
                    failedAt = System.currentTimeMillis();
                    AppLog.w("recommendations (screensaver): " + last);
                }
            } finally {
                fetching = false;
                notifyListeners();
            }
        });
    }

    /**
     * Genre, runtime and service for picks shown past the first page, which the refresh doesn't fetch (it only
     * prepares this hour's three of each tab). In the background, once; the cards redraw when they arrive.
     */
    void details(List<Pick> shown) {
        final List<Pick> todo = new ArrayList<>();
        synchronized (asked) {
            for (Pick p : shown) if (!p.detailed && asked.add(key(p))) todo.add(p);
        }
        if (todo.isEmpty() || !hasKey(context)) return;
        io.execute(() -> {
            boolean changed = false;
            for (Pick p : todo) {
                if (p.detailed) continue;
                try {
                    fetchDetails(p);
                    changed = true;
                } catch (Exception e) {
                    AppLog.w("recommendation details: " + e.getMessage());
                }
            }
            if (!changed) return;
            save();
            notifyListeners();
        });
    }

    /** This hour's picks for the three tabs (Explore, Movies, Shows), without repeats. */
    List<Pick> wanted() {
        List<Pick> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String kind : new String[] {null, "movie", "tv"}) {
            for (Pick p : now(kind)) if (seen.add(key(p))) out.add(p);
        }
        return out;
    }

    /** Movies and shows are numbered separately on TMDB: a pick is identified by type + number. */
    static String key(Pick p) {
        return p.kind + ":" + p.id;
    }

    private void notifyListeners() {
        main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onRecs(); });
    }

    // MARK: - TMDB

    /** The genres that can be blocked in Settings (Anime, Doramas and Nacionais are not genres; Infantil has its own switch). */
    static String[][] blockableGenres() {
        List<String[]> out = new ArrayList<>();
        for (String[] g : ExploreActivity.GENRES) {
            if (g[5] != null || g[6] != null || g[0].equals("infantil")) continue;
            if (g[3] != null || g[4] != null) out.add(g);
        }
        return out.toArray(new String[0][]);
    }

    /** TMDB genre ids blocked in Settings for movies ("movie") or shows ("tv"). */
    static java.util.Set<Integer> blockedIds(String kind) {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        String keys = "," + Prefs.blockedGenres() + ",";
        if (keys.length() <= 2) return out;
        for (String[] g : blockableGenres()) {
            String id = "tv".equals(kind) ? g[4] : g[3];
            if (id != null && keys.contains("," + g[0] + ",")) out.add(Integer.parseInt(id));
        }
        return out;
    }

    /** The title has a genre blocked in Settings. */
    static boolean blocked(JSONObject o, String kind) {
        java.util.Set<Integer> no = blockedIds(kind);
        JSONArray g = o.optJSONArray("genre_ids");
        if (no.isEmpty() || g == null) return false;
        for (int i = 0; i < g.length(); i++) if (no.contains(g.optInt(i))) return true;
        return false;
    }

    /** Only what is worth showing: rated well by enough people, and not kids, family, news, reality or talk shows. */
    private static boolean good(JSONObject o, double minVote, int minCount) {
        if (o.optDouble("vote_average", 0) < minVote || o.optInt("vote_count", 0) < minCount) return false;
        // Nothing old: shows that started before 2016, movies from before 2015.
        String first = o.optString("first_air_date", ""), released = o.optString("release_date", "");
        if (!first.isEmpty() && first.compareTo("2016") < 0) return false;
        if (!released.isEmpty() && released.compareTo("2015") < 0) return false;
        JSONArray g = o.optJSONArray("genre_ids");
        if (g != null) for (int i = 0; i < g.length(); i++) {
            int id = g.optInt(i);
            if (id == 16 || id == 10762 || id == 10751 || id == 10763 || id == 10764 || id == 10767) return false;
        }
        return true;
    }

    private void fetchList(int p) throws Exception {
        // The services the TV has, by their TMDB ids in your region.
        Map<Integer, String[]> services = new HashMap<>();
        JSONArray providers = get("/watch/providers/movie?language=" + lang() + "&watch_region=" + Tmdb.region()).getJSONArray("results");
        for (int i = 0; i < providers.length(); i++) {
            JSONObject o = providers.getJSONObject(i);
            int pid = o.getInt("provider_id");
            String pname = o.optString("provider_name"), pkg = Providers.app(context, pid, pname);
            if (pkg != null) services.put(pid, new String[] {pname, pname, pkg});
        }
        if (services.isEmpty()) throw new IOException("none of the TV's streaming services are on TMDB");
        StringBuilder ids = new StringBuilder();
        for (int id : services.keySet()) ids.append(ids.length() == 0 ? "" : "|").append(id);
        String common = "&language=" + lang() + "&watch_region=" + Tmdb.region() + "&with_watch_monetization_types=flatrate&include_adult=false"
                + "&sort_by=popularity.desc&with_watch_providers=" + URLEncoder.encode(ids.toString(), "UTF-8");
        if (Prefs.kidsMode()) {   // kid profile: only kids, family and animation titles, from the TV's services
            List<Pick> kidMovies = new ArrayList<>(), kidShows = new ArrayList<>();
            for (String kind : new String[] {"movie", "tv"}) {
                boolean movie = kind.equals("movie");
                JSONArray r = get("/discover/" + kind + "?vote_count.gte=" + (movie ? 150 : 60) + "&with_genres=" + (movie ? "10751|16" : "10751|10762|16")
                        + (movie ? "&certification_country=BR&certification.lte=10" : "") + common).getJSONArray("results");
                List<Pick> candidates = new ArrayList<>();
                for (int i = 0; i < r.length() && candidates.size() < 20; i++) add(candidates, r.getJSONObject(i), kind);
                for (Pick pick : candidates) {
                    try {
                        fetchDetails(pick);
                    } catch (Exception e) {
                        continue;
                    }
                    if (pick.pkg != null) (movie ? kidMovies : kidShows).add(pick);
                }
            }
            List<Pick> kids = new ArrayList<>();
            alternate(kids, new java.util.HashSet<>(), kidMovies, kidShows, 24);
            if (kids.isEmpty()) throw new IOException("TMDB returned no kids titles");
            synchronized (asked) {
                asked.clear();
            }
            picks = kids;
            picksKids = true;
            period = p;
            listAt = System.currentTimeMillis();
            listLanguage = Ui.language;
            return;
        }
        // 1. Trending today/week + 2. Diverse discovery pool across multiple pages (rotated daily so each day brings fresh titles).
        java.util.Set<String> recent = recentShown();
        List<Pick> hotMovies = new ArrayList<>(), hotShows = new ArrayList<>();
        for (String kind : new String[] {"movie", "tv"}) {
            JSONArray hot = get("/trending/" + kind + "/day?language=" + lang()).getJSONArray("results");
            for (int pg = 1; pg <= 2; pg++) {
                JSONArray week = get("/trending/" + kind + "/week?language=" + lang() + "&page=" + pg).getJSONArray("results");
                for (int i = 0; i < week.length(); i++) hot.put(week.getJSONObject(i));
            }
            List<Pick> candidates = new ArrayList<>();
            java.util.Set<String> cSeen = new java.util.HashSet<>();
            for (int i = 0; i < hot.length(); i++) {
                JSONObject o = hot.getJSONObject(i);
                if (good(o, 6.8, 150) && !blocked(o, kind)) {
                    List<Pick> tmp = new ArrayList<>();
                    add(tmp, o, kind);
                    if (!tmp.isEmpty() && cSeen.add(key(tmp.get(0))) && !Tmdb.isSeen(context, kind, tmp.get(0).id)) {
                        candidates.add(tmp.get(0));
                    }
                }
            }
            java.util.Collections.shuffle(candidates, new java.util.Random(daySeed() ^ (kind.equals("movie") ? 11L : 23L)));
            // Titles not shown in the last 3 days come first.
            candidates.sort((a, b) -> Boolean.compare(recent.contains(key(a)), recent.contains(key(b))));
            List<Pick> target = kind.equals("movie") ? hotMovies : hotShows;
            for (Pick pick : candidates) {
                if (target.size() >= 14) break;
                try {
                    fetchDetails(pick);
                } catch (Exception e) {
                    continue;
                }
                if (pick.pkg != null && pick.watchable) target.add(pick);
            }
        }
        // 2. Recent & acclaimed releases on the TV's services across rotating pages (prevents showing the exact same 10 series every day).
        StringBuilder noMovie = new StringBuilder("10751,16,10402"), noShow = new StringBuilder("16,10762,10751,10763,10764,10767");
        for (int no : blockedIds("movie")) noMovie.append(',').append(no);   // genres blocked in Settings also leave the new releases
        for (int no : blockedIds("tv")) noShow.append(',').append(no);
        int pOffset = (int) (Math.abs(daySeed()) % 3);   // rotates pages 1..3 daily
        List<Pick> newMovies = new ArrayList<>(), newShows = new ArrayList<>();
        java.util.Set<String> mSeen = new java.util.HashSet<>(), sSeen = new java.util.HashSet<>();
        for (int pg : new int[] {1 + pOffset, 1 + ((pOffset + 1) % 3)}) {
            JSONArray movies = get("/discover/movie?vote_count.gte=250&vote_average.gte=6.9&without_genres=" + noMovie
                    + "&primary_release_date.gte=" + day(-540) + "&primary_release_date.lte=" + day(0) + "&page=" + pg + common).getJSONArray("results");
            for (int i = 0; i < movies.length(); i++) {
                JSONObject o = movies.getJSONObject(i);
                if (!blocked(o, "movie") && !Tmdb.isSeen(context, "movie", o.optInt("id"))) {
                    List<Pick> tmp = new ArrayList<>();
                    add(tmp, o, "movie");
                    if (!tmp.isEmpty() && mSeen.add(key(tmp.get(0)))) newMovies.add(tmp.get(0));
                }
            }
            JSONArray shows = get("/discover/tv?vote_count.gte=80&vote_average.gte=7.0&without_genres=" + noShow
                    + "&first_air_date.gte=2017-01-01&air_date.gte=" + day(-180) + "&air_date.lte=" + day(0) + "&page=" + pg + common).getJSONArray("results");
            for (int i = 0; i < shows.length(); i++) {
                JSONObject o = shows.getJSONObject(i);
                if (!blocked(o, "tv") && !Tmdb.isSeen(context, "tv", o.optInt("id"))) {
                    List<Pick> tmp = new ArrayList<>();
                    add(tmp, o, "tv");
                    if (!tmp.isEmpty() && sSeen.add(key(tmp.get(0)))) newShows.add(tmp.get(0));
                }
            }
        }
        // Also mix in top-rated titles on the user's services for deeper variety.
        try {
            int topPg = 1 + (int) (Math.abs(daySeed() / 7) % 3);
            JSONArray topM = get("/discover/movie?vote_count.gte=1200&vote_average.gte=7.6&without_genres=" + noMovie
                    + "&primary_release_date.gte=2015-01-01&primary_release_date.lte=" + day(0) + "&page=" + topPg
                    + common.replace("sort_by=popularity.desc", "sort_by=vote_average.desc")).getJSONArray("results");
            for (int i = 0; i < topM.length(); i++) {
                JSONObject o = topM.getJSONObject(i);
                if (!blocked(o, "movie") && !Tmdb.isSeen(context, "movie", o.optInt("id"))) {
                    List<Pick> tmp = new ArrayList<>();
                    add(tmp, o, "movie");
                    if (!tmp.isEmpty() && mSeen.add(key(tmp.get(0)))) newMovies.add(tmp.get(0));
                }
            }
            JSONArray topS = get("/discover/tv?vote_count.gte=500&vote_average.gte=7.8&without_genres=" + noShow
                    + "&first_air_date.gte=2016-01-01&page=" + topPg
                    + common.replace("sort_by=popularity.desc", "sort_by=vote_average.desc")).getJSONArray("results");
            for (int i = 0; i < topS.length(); i++) {
                JSONObject o = topS.getJSONObject(i);
                if (!blocked(o, "tv") && !Tmdb.isSeen(context, "tv", o.optInt("id"))) {
                    List<Pick> tmp = new ArrayList<>();
                    add(tmp, o, "tv");
                    if (!tmp.isEmpty() && sSeen.add(key(tmp.get(0)))) newShows.add(tmp.get(0));
                }
            }
        } catch (Exception ignored) {
        }
        java.util.Collections.shuffle(newMovies, new java.util.Random(daySeed() ^ 0x4D4F56L));
        java.util.Collections.shuffle(newShows, new java.util.Random(daySeed() ^ 0x534857L));
        // Titles in the TV's language first, and titles not shown in the last 3 days prioritized.
        for (List<Pick> group : java.util.Arrays.asList(hotMovies, hotShows, newMovies, newShows)) {
            group.sort((a, b) -> {
                int rec = Boolean.compare(recent.contains(key(a)), recent.contains(key(b)));
                if (rec != 0) return rec;
                return Ui.en ? 0 : Boolean.compare(b.localized, a.localized);
            });
        }
        // Trending + fresh discoveries interleaved, without repeats, up to 30.
        List<Pick> list = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        alternate(list, seen, hotMovies, hotShows, 14);
        alternate(list, seen, newMovies, newShows, 30);
        if (list.isEmpty()) throw new IOException("TMDB returned no recommendations");
        rememberShown(list);
        synchronized (asked) {
            asked.clear();
        }
        picks = list;
        picksKids = false;
        period = p;
        listAt = System.currentTimeMillis();
        listLanguage = Ui.language;
        listDay = day(0);
    }

    /** Language of titles and genres; the services come from the region. */
    private static String lang() {
        if (Ui.ru) return "ru-RU";
        if (Ui.es) return "ES".equals(java.util.Locale.getDefault().getCountry()) ? "es-ES" : "es-MX";
        if (Ui.de) return "de-DE";   // TMDB's de-AT and de-CH have few translations of their own
        if (Ui.fr) return "fr-FR";
        if (Ui.tur) return "tr-TR";
        if (Ui.he) return "he-IL";
        return Ui.en ? "en-US" : "pt-BR";
    }

    private static void alternate(List<Pick> out, java.util.Set<String> seen, List<Pick> a, List<Pick> b, int max) {
        for (int i = 0; i < Math.max(a.size(), b.size()) && out.size() < max; i++) {
            if (i < a.size() && seen.add(key(a.get(i)))) out.add(a.get(i));
            if (i < b.size() && out.size() < max && seen.add(key(b.get(i)))) out.add(b.get(i));
        }
    }

    private static long daySeed() {
        Calendar cal = Calendar.getInstance();
        return cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR);
    }

    private java.util.Set<String> recentShown() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            JSONObject o = new JSONObject(cache.getString("recentShown", "{}"));
            String cutoff = day(-3);
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                if (o.optString(k, "").compareTo(cutoff) >= 0) out.add(k);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void rememberShown(List<Pick> list) {
        try {
            JSONObject o = new JSONObject(cache.getString("recentShown", "{}"));
            String today = day(0), cutoff = day(-3);
            JSONObject clean = new JSONObject();
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                String d = o.optString(k, "");
                if (d.compareTo(cutoff) >= 0) clean.put(k, d);
            }
            for (int i = 0; i < Math.min(10, list.size()); i++) clean.put(key(list.get(i)), today);
            cache.edit().putString("recentShown", clean.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** The date `offset` days from today, as "2026-10-19" (negative = in the past). */
    private static String day(int offset) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, offset);
        return String.format(Locale.US, "%04d-%02d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
    }

    private static void add(List<Pick> list, JSONObject o, String kind) {
        String backdrop = o.optString("backdrop_path", "");
        if (backdrop.isEmpty() || "null".equals(backdrop)) return;
        Pick p = new Pick();
        p.id = o.optInt("id");
        p.kind = kind;
        String field = kind.equals("movie") ? "title" : "name";
        p.title = o.optString(field);
        p.backdrop = backdrop;
        p.localized = localized(p.title, o, field);
        list.add(p);
    }

    /** Genre, runtime (or seasons) and the service it's on, among the ones the TV has. */
    private void fetchDetails(Pick p) throws Exception {
        String append = "watch/providers,images" + ("movie".equals(p.kind) ? ",release_dates" : "");
        JSONObject o = get("/" + p.kind + "/" + p.id
                + "?language=" + lang() + "&append_to_response=" + append + "&include_image_language=null," + Ui.language + ",en");
        p.title = title(p, o);
        p.overview = o.optString("overview", "").trim();
        p.watchable = isWatchableAtHome(p, o);
        String[] best = bestBackdrops(o.optJSONObject("images"));
        if (best[0] != null) p.backdrop = best[0];
        p.backdropB = best[1];
        List<String> parts = new ArrayList<>();
        JSONArray genres = o.optJSONArray("genres");
        if (p.kind.equals("tv")) parts.add(Ui.tr("Série", "Series"));
        if (genres != null && genres.length() > 0) {
            String name = genres.getJSONObject(0).optString("name");
            parts.add(Ui.en ? name : genre(name));
        }
        if (p.kind.equals("movie")) {
            int minutes = o.optInt("runtime");
            if (minutes > 0 && Ui.he) parts.add(minutes >= 60 ? (minutes / 60) + " שע' " + (minutes % 60) + " דק'" : minutes + " דק'");
            else if (minutes > 0 && Ui.ru) parts.add(minutes >= 60 ? (minutes / 60) + " ч " + (minutes % 60) + " мин" : minutes + " мин");
            else if (minutes > 0 && Ui.tur) parts.add(minutes >= 60 ? (minutes / 60) + " sa " + (minutes % 60) + " dk" : minutes + " dk");
            else if (minutes > 0 && Ui.en) parts.add(minutes >= 60 ? (minutes / 60) + "h " + (minutes % 60) + "m" : minutes + "m");
            else if (minutes > 0) parts.add(minutes >= 60 ? (minutes / 60) + " h " + (minutes % 60) + " min" : minutes + " min");
        } else {
            int seasons = o.optInt("number_of_seasons");
            if (seasons > 0 && Ui.he) parts.add(seasons == 1 ? "עונה אחת" : seasons + " עונות");
            else if (seasons > 0 && Ui.ru) parts.add(Russian.count(seasons, "сезон", "сезона", "сезонов"));
            else if (seasons > 0 && Ui.en) parts.add(seasons == 1 ? "1 season" : seasons + " seasons");
            else if (seasons > 0 && Ui.de) parts.add(seasons == 1 ? "1 Staffel" : seasons + " Staffeln");
            else if (seasons > 0 && Ui.fr) parts.add(seasons == 1 ? "1 saison" : seasons + " saisons");
            else if (seasons > 0 && Ui.tur) parts.add(seasons + " sezon");
            else if (seasons > 0) parts.add(seasons == 1 ? "1 temporada" : seasons + " temporadas");
        }
        JSONObject wp = o.optJSONObject("watch/providers");
        JSONObject br = wp == null ? null : wp.optJSONObject("results") == null ? null : wp.optJSONObject("results").optJSONObject(Tmdb.region());
        JSONArray flat = br == null ? null : br.optJSONArray("flatrate");
        for (int i = 0; flat != null && i < flat.length() && p.app == null; i++) {
            JSONObject fp = flat.getJSONObject(i);
            String pkg = Providers.app(context, fp.optInt("provider_id"), fp.optString("provider_name"));
            String[] s = pkg == null ? null : new String[] {fp.optString("provider_name"), fp.optString("provider_name"), pkg};
            if (s != null) {
                p.app = s[1];
                p.pkg = s[2];
            }
        }
        if (p.app != null) parts.add(SERVICE_NAME.containsKey(p.app) ? SERVICE_NAME.get(p.app) : p.app);
        p.meta = String.join(" · ", parts);
        p.detailed = true;
    }

    /**
     * True if a movie is actually watchable at home (has streaming/rent/buy providers in the region, or a digital/
     * physical/TV release date <= today, or is older than 75 days). Filters out movies currently only in theaters.
     */
    private static boolean isWatchableAtHome(Pick p, JSONObject o) {
        if (!"movie".equals(p.kind)) return true;
        JSONObject wp = o.optJSONObject("watch/providers");
        JSONObject br = wp == null ? null : wp.optJSONObject("results") == null ? null : wp.optJSONObject("results").optJSONObject(Tmdb.region());
        if (br != null) {
            for (String kind : new String[] {"flatrate", "free", "ads", "rent", "buy"}) {
                JSONArray arr = br.optJSONArray(kind);
                if (arr != null && arr.length() > 0) return true;
            }
        }
        String today = day(0), theaterCutoff = day(-75);
        JSONObject rd = o.optJSONObject("release_dates");
        JSONArray results = rd == null ? null : rd.optJSONArray("results");
        boolean hasRecentTheatrical = false;
        if (results != null) {
            for (int i = 0; i < results.length(); i++) {
                JSONObject r = results.optJSONObject(i);
                if (r == null) continue;
                String iso = r.optString("iso_3166_1");
                if (!Tmdb.region().equals(iso) && !"US".equals(iso)) continue;
                JSONArray dates = r.optJSONArray("release_dates");
                for (int j = 0; dates != null && j < dates.length(); j++) {
                    JSONObject d = dates.optJSONObject(j);
                    if (d == null) continue;
                    int type = d.optInt("type");
                    String dt = d.optString("release_date", "");
                    if (dt.length() >= 10) dt = dt.substring(0, 10);
                    if (type >= 4 && dt.length() == 10 && dt.compareTo(today) <= 0) return true;   // Digital / Physical / TV
                    if (type <= 3 && dt.length() == 10 && dt.compareTo(theaterCutoff) >= 0) hasRecentTheatrical = true;
                }
            }
        }
        String rel = o.optString("release_date", "");
        if (hasRecentTheatrical || (rel.length() == 10 && rel.compareTo(theaterCutoff) >= 0)) return false;
        return true;
    }

    /** A title reads in the TV's language when it is the work's own language or TMDB has a translation of it. */
    private static boolean localized(String title, JSONObject o, String field) {
        return Ui.language.equals(o.optString("original_language")) || !title.equalsIgnoreCase(o.optString("original_" + field));
    }

    /**
     * Without a title in the TV's language TMDB answers with the original one, so a Korean series on a German TV reads
     * "닥터X: 하얀 마피아의 시대". TMDB only looks at the exact region (pt-BR, es-MX, tr-TR), so first a title from
     * another region of the same language (pt-PT, es-ES), then the English one, when TMDB has them (one or two more
     * requests, only for those titles). Sets `p.localized`: the English title doesn't count.
     */
    private String title(Pick p, JSONObject o) {
        String field = p.kind.equals("movie") ? "title" : "name";
        String own = o.optString(field, p.title);
        String original = o.optString("original_language");
        p.localized = !own.isEmpty() && localized(own, o, field);
        if (Ui.en || own.isEmpty() || p.localized) return own;
        try {
            JSONArray all = get("/" + p.kind + "/" + p.id + "/translations").optJSONArray("translations");
            for (int i = 0; all != null && i < all.length(); i++) {
                JSONObject t = all.optJSONObject(i);
                if (t == null || !Ui.language.equals(t.optString("iso_639_1"))) continue;
                JSONObject data = t.optJSONObject("data");
                String same = data == null ? "" : data.optString(field).trim();
                if (!same.isEmpty()) {
                    p.localized = true;
                    return same;
                }
            }
        } catch (Exception ignored) {
            // no translations: on to the English title
        }
        if ("en".equals(original)) return own;
        try {
            String english = get("/" + p.kind + "/" + p.id + "?language=en-US").optString(field);
            return english.isEmpty() ? own : english;
        } catch (Exception e) {
            return own;
        }
    }

    /** TV genres that TMDB returns in English even in pt-BR. */
    private static final String[][] GENRES_PT = {
        {"Action & Adventure", "Ação e Aventura"}, {"Sci-Fi & Fantasy", "Ficção Científica e Fantasia"},
        {"War & Politics", "Guerra e Política"}, {"Kids", "Infantil"}, {"News", "Notícias"}, {"Soap", "Novela"},
        {"Talk", "Entrevistas"},
    };
    private static final String[][] GENRES_ES = {
        {"Action & Adventure", "Acción y Aventura"}, {"Sci-Fi & Fantasy", "Ciencia ficción y Fantasía"},
        {"War & Politics", "Guerra y Política"}, {"Kids", "Infantil"}, {"News", "Noticias"},
        {"Soap", "Telenovela"}, {"Talk", "Entrevistas"},
    };
    private static final String[][] GENRES_DE = {
        {"Action & Adventure", "Action & Abenteuer"}, {"War & Politics", "Krieg & Politik"}, {"Kids", "Kinder"},
        {"News", "Nachrichten"}, {"Soap", "Seifenoper"}, {"Talk", "Talkshow"},
    };

    private static String genre(String name) {
        if (Ui.ru) return Russian.text(name);
        if (Ui.fr) return French.text(name);
        if (Ui.tur) return Turkish.text(name);
        if (Ui.he) return Hebrew.text(name);
        for (String[] g : Ui.es ? GENRES_ES : Ui.de ? GENRES_DE : GENRES_PT) if (g[0].equalsIgnoreCase(name)) return g[1];
        return name;
    }

    /**
     * The title's best backdrop: no text written over it (our own text goes on top of it), the closest to 1920 wide
     * (larger only costs download, disk and decoding) and, on a tie, the highest rated.
     */
    private static String[] bestBackdrops(JSONObject images) {
        // [0] image A, the best; [1] image B, the next best without text (null when the title has no other).
        JSONArray list = images == null ? null : images.optJSONArray("backdrops");
        String best = null, second = null;
        double bestScore = -1, secondScore = -1;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject b = list.optJSONObject(i);
            if (b == null || b.optString("file_path", "").isEmpty()) continue;
            boolean textless = b.isNull("iso_639_1");
            int width = b.optInt("width");
            double score = (textless ? 1e7 : 0) + Math.min(width, 1920) * 100 - Math.max(0, width - 1920) + b.optDouble("vote_average", 0);
            if (score > bestScore) {
                second = best;
                secondScore = bestScore;
                bestScore = score;
                best = b.optString("file_path");
            } else if (score > secondScore) {
                secondScore = score;
                second = b.optString("file_path");
            }
        }
        // B must be a clean picture (no title written on it) and wide enough not to look soft on the TV.
        if (secondScore < 1e7 + 1280 * 100) second = null;
        return new String[] {best, second};
    }

    private String[] service(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        String[] first = null;
        for (String[] s : SERVICES) {
            if (!(s[0].equals("max") ? n.matches(".*\\bmax\\b.*") : n.contains(s[0]))) continue;
            if (installed(s[2])) return s;
            if (first == null) first = s;
        }
        return first;
    }

    private boolean installed(String pkg) {
        return HomeApps.launchIntent(context.getPackageManager(), pkg) != null;
    }

    private long sourceStamp() {
        long stamp = Prefs.tmdbKey().hashCode() * 31L + Tmdb.region().hashCode();
        for (String[] service : SERVICES) stamp = stamp * 31L + (installed(service[2]) ? service[2].hashCode() : 0);
        stamp = stamp * 31L + Prefs.providersStamp();
        stamp = stamp * 31L + Prefs.blockedGenres().hashCode();   // genres blocked in Settings: the list is fetched again
        stamp = stamp * 31L + (Prefs.kidsMode() ? 7 : 0);          // a kid profile has its own list
        stamp = stamp * 31L + 2;   // filter version: 2 = blocked genres also leave the new releases (refetch once)
        return stamp;
    }

    private JSONObject get(String path) throws IOException, org.json.JSONException {
        String key = readKey();
        if (key == null) throw new IOException("no TMDB key");
        boolean bearer = key.startsWith("eyJ");   // read access token (v4) or API key (v3)
        String url = API + path + (bearer ? "" : (path.contains("?") ? "&" : "?") + "api_key=" + URLEncoder.encode(key, "UTF-8"));
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Accept", "application/json");
        if (bearer) c.setRequestProperty("Authorization", "Bearer " + key);
        try {
            int code = c.getResponseCode();
            if (code == 401) throw new IOException("TMDB rejected the key");
            if (code != 200) throw new IOException("TMDB returned HTTP " + code);
            return new JSONObject(read(c.getInputStream()));
        } finally {
            c.disconnect();
        }
    }

    private String readKey() {
        String key = Prefs.tmdbKey();
        return key.isEmpty() ? null : key;
    }

    // MARK: - Images (TMDB originals on disk, up to 24 so the whole list fits; this hour's kept ready in memory)

    private void download(String path) throws IOException {
        File f = imageFile(path);
        if (f.exists()) return;
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        File part = new File(f.getPath() + ".part");
        HttpURLConnection c = (HttpURLConnection) new URL(IMAGES + path).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw e;
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(f)) throw new IOException("couldn't save the image");
        prune(f.getParentFile());
    }

    /** Reads the original (≥ 1920 wide) and builds the backdrop (Backdrop: cards plus frosted and glass versions). */
    private void loadImage(Pick p, String key) {
        synchronized (images) {
            if (images.containsKey(key)) return;
        }
        File f = imageFile(key);
        try {
            download(key);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), bounds);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            while (bounds.outWidth / (opts.inSampleSize * 2) >= Backdrop.W) opts.inSampleSize *= 2;
            Bitmap b = BitmapFactory.decodeFile(f.getPath(), opts);
            if (b == null) throw new IOException("unreadable image");
            AppLog.w("backdrop \u201c" + p.title + "\u201d: " + bounds.outWidth + "×" + bounds.outHeight);
            boolean forLight = light;
            Backdrop backdrop = Backdrop.make(b, forLight);
            if (forLight != light) return;   // the design changed midway: this one is stale
            synchronized (images) {
                images.put(key, backdrop);
                while (images.size() > imageRoom(forLight)) images.remove(images.keySet().iterator().next());
            }
            notifyListeners();
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            synchronized (images) { imageFailedAt.put(key, System.currentTimeMillis()); }
            AppLog.w("recommendation image: " + e.getMessage());
        }
    }

    /** How many finished photos stay in memory: 10 on the light design, 4 on the dark one (bigger layers). */
    int imageRoom() {
        return imageRoom(light);
    }

    private static int imageRoom(boolean forLight) {
        return forLight ? 10 : 4;
    }

    void trim() {
        // Explore's picks stay: the home screen opens on that tab, so its cards are never gray when you come back.
        java.util.Set<String> keep = new java.util.HashSet<>();
        for (Pick p : now(null)) if (p.backdrop != null) keep.add(shown(p));
        synchronized (images) {
            images.keySet().retainAll(keep);
        }
    }

    private static void prune(File dir) {
        // A download cut off when the system stopped the app leaves its .part behind.
        long stale = System.currentTimeMillis() - 10 * 60_000L;
        File[] parts = dir.listFiles((d, name) -> name.endsWith(".part"));
        for (int i = 0; parts != null && i < parts.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            if (parts[i].lastModified() < stale) parts[i].delete();
        }
        File[] files = dir.listFiles((d, name) -> !name.endsWith(".part"));
        if (files == null || files.length <= 48) return;
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < files.length - 48; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }

    // MARK: - List cache

    private void save() {
        try {
            JSONArray a = new JSONArray();
            for (Pick p : picks) {
                a.put(new JSONObject().put("id", p.id).put("kind", p.kind).put("title", p.title).put("backdrop", p.backdrop)
                        .put("backdropB", p.backdropB == null ? "" : p.backdropB).put("overview", p.overview)
                        .put("meta", p.meta).put("app", p.app == null ? "" : p.app).put("pkg", p.pkg == null ? "" : p.pkg)
                        .put("detailed", p.detailed));
            }
            cache.edit().putString("picks", a.toString()).putInt("period", period).putLong("listAt", listAt)
                    .putString("language", listLanguage).putString("listDay", listDay)
                    .putLong("keyStamp", keyStamp).putInt("version", CACHE_VERSION).apply();
        } catch (Exception ignored) {
        }
    }

    private void saveContinue(List<Pick> list) {
        try {
            JSONArray a = new JSONArray();
            for (Pick p : list) {
                a.put(new JSONObject().put("id", p.id).put("kind", p.kind).put("title", p.title).put("backdrop", p.backdrop)
                        .put("backdropB", p.backdropB == null ? "" : p.backdropB).put("overview", p.overview)
                        .put("meta", p.meta).put("app", p.app == null ? "" : p.app).put("pkg", p.pkg == null ? "" : p.pkg)
                        .put("detailed", true).put("imdb", p.imdb).put("video", p.video).put("progress", (double) p.progress));
            }
            cache.edit().putString("cont", a.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private static List<Pick> parse(JSONArray a) {
        List<Pick> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Pick p = new Pick();
            p.id = o.optInt("id");
            p.kind = o.optString("kind");
            p.title = o.optString("title");
            p.backdrop = o.optString("backdrop");
            p.backdropB = o.optString("backdropB").isEmpty() ? null : o.optString("backdropB");
            p.overview = o.optString("overview");
            p.meta = o.optString("meta");
            p.app = o.optString("app").isEmpty() ? null : o.optString("app");
            p.pkg = o.optString("pkg").isEmpty() ? null : o.optString("pkg");
            p.detailed = o.optBoolean("detailed");
            p.imdb = o.optString("imdb", null);
            p.video = o.optString("video", null);
            p.progress = (float) o.optDouble("progress", 0);
            out.add(p);
        }
        return out;
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    /** "faltam 45 min", or past an hour "falta 1 h 48 min" / "faltam 2 h". */
    static String timeLeft(long min) {
        if (min < 60) return "faltam " + min + " min";
        long h = min / 60, m = min % 60;
        return (h == 1 ? "falta " : "faltam ") + h + " h" + (m > 0 ? " " + m + " min" : "");
    }
}
