package com.jellyarr.addon;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.jellyarr.addons.api.Host;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Jellyarr Bridge: a Stremio addon served from inside the app, so Stremio, Nuvio and other
 * Stremio-addon players on the home network can play the Jellyfin library and get subtitles.
 *
 * <ul>
 *   <li><b>Catalogs / meta</b>: the Jellyfin movie and TV libraries. Items with an IMDb id are listed
 *       under that id, so the player shows the local file next to every other source of the title.</li>
 *   <li><b>Streams, local</b>: direct-play URLs from Jellyfin, with Jellyfin's external subtitles.</li>
 *   <li><b>Subtitles</b>: SubDL, Wyzie, SubSource and OpenSubtitles for what the player is playing (from Jellyfin or
 *       any other addon), checked and synced against the file, and the same for Jellyfin's own subtitle search.</li>
 * </ul>
 *
 * Every route sits under a random key ({@code /<key>/manifest.json}), because the bridge listens on
 * the local network and hands out Jellyfin-authenticated URLs.
 */
public final class StremioBridge {

    private static final String TAG = "StremioBridge";
    public static final int PORT = 7070;
    private static final String PREFS = "stremio_bridge";
    private static final String JF = "http://127.0.0.1:8096";
    private static final String CINEMETA = "https://v3-cinemeta.strem.io";
    private static final String OPENSUBS = "https://opensubtitles-v3.strem.io";
    // Package-private and not final so tests can point them at a local server.
    static String subdlApi = "https://api.subdl.com/api/v1/subtitles";
    static String subdlDl = "https://dl.subdl.com";
    static String wyzieApi = "https://sub.wyzie.io";
    static String subsourceApi = "https://api.subsource.net/api/v1";
    static String oscomApi = "https://api.opensubtitles.com/api/v1";
    private static final int MAX_ADDONS = 5;
    private static final long META_TTL_MS = 6 * 60 * 60 * 1000L;
    private static final long SUBS_TTL_MS = 15 * 60 * 1000L;
    /** After the first source has subtitles, how long the others get before the list is sent. */
    static final long SUBS_GRACE_MS = 1000L;
    /** How long the best candidates get to be downloaded and checked before the list is sent unchecked. */
    static final long SUBS_CHECK_WAIT_MS = 1200L;
    /** After the first indexer has results, how long the others get before the stream list is sent. */
    static final long SEARCH_GRACE_MS = 1500L;

    /**
     * Runs {@code jobs} in parallel and returns what has arrived by {@code hardEnd}, or {@code graceMs} after the
     * first job that returned something, whichever is first. Jobs still running are left to finish (their answers
     * are cached by whoever runs them). {@code stats}: [0] jobs that returned something, [1] jobs still running.
     */
    static <T> List<T> collectProgressive(List<Callable<List<T>>> jobs, ExecutorService pool, long graceMs, long hardEnd, int[] stats) {
        java.util.concurrent.CompletionService<List<T>> cs = new java.util.concurrent.ExecutorCompletionService<>(pool);
        for (Callable<List<T>> j : jobs) cs.submit(j);
        List<T> all = new ArrayList<>();
        long softEnd = Long.MAX_VALUE;
        int pending = jobs.size(), arrived = 0;
        while (pending > 0) {
            long wait = Math.min(hardEnd, softEnd) - System.currentTimeMillis();
            if (wait <= 0) break;
            try {
                Future<List<T>> f = cs.poll(wait, TimeUnit.MILLISECONDS);
                if (f == null) break;
                pending--;
                List<T> got = f.get();
                if (got != null && !got.isEmpty()) {
                    all.addAll(got);
                    arrived++;
                    if (softEnd == Long.MAX_VALUE) softEnd = System.currentTimeMillis() + graceMs;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                pending--;
                Log.w(TAG, "source: " + t.getClass().getSimpleName() + " " + t.getMessage());
            }
        }
        if (stats != null && stats.length >= 2) { stats[0] = arrived; stats[1] = pending; }
        return all;
    }
    private static final int PAGE = 50;
    private static final long INDEX_TTL_MS = 5 * 60 * 1000L;

    private static final StremioBridge INSTANCE = new StremioBridge();

    public static StremioBridge getInstance() { return INSTANCE; }

    private volatile Context app;
    private volatile ServerSocket server;
    private volatile ExecutorService pool;
    private volatile String lastError;

    // Jellyfin caches
    private volatile String jfUserId;
    private volatile long indexBuiltAt;
    private volatile Map<String, List<String>> imdbToItems = Collections.emptyMap();

    private static final class CachedJson {
        final long at;
        final JSONObject json;
        CachedJson(long at, JSONObject json) { this.at = at; this.json = json; }
    }

    private final Map<String, CachedJson> jsonCache = Collections.synchronizedMap(
            new LinkedHashMap<String, CachedJson>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedJson> e) {
                    return size() > 300;
                }
            });

    private StremioBridge() {}

    /** What the app lends (set once by {@link StremioAddon}); the bridge never reaches into the app itself. */
    private static volatile Host host;

    static void setHost(Host h) { host = h; }

    private static Host host() {
        Host h = host;
        if (h == null) throw new IllegalStateException("addon not initialised");
        return h;
    }

    private static String lanIp() {
        Host h = host;
        return h == null ? null : h.lanIp();
    }

    private static String tr(String en) {
        Host h = host;
        return h == null ? en : h.tr(en);
    }

    // ------------------------------------------------------------------ prefs & lifecycle

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- per-URL settings: a configured addon URL (/<key>/c/<settings>/...) carries its own settings, like any
    // other configurable Stremio addon. They override the phone's settings for that request only.
    private static final ThreadLocal<JSONObject> REQ_CFG = new ThreadLocal<>();

    private static boolean cfgBool(Context c, String k, boolean d) {
        JSONObject o = REQ_CFG.get();
        if (o != null && o.has(k)) return o.optBoolean(k, d);
        return prefs(c).getBoolean(k, d);
    }

    private static String cfgStr(Context c, String k, String d) {
        JSONObject o = REQ_CFG.get();
        if (o != null && o.has(k)) return o.optString(k, d);
        return prefs(c).getString(k, d);
    }

    private static int cfgInt(Context c, String k, int d) {
        JSONObject o = REQ_CFG.get();
        if (o != null && o.has(k)) return o.optInt(k, d);
        try {
            return prefs(c).getInt(k, d);
        } catch (ClassCastException e) {
            return d;
        }
    }

    /** Setting names a configured URL may carry (the same names the phone stores). */
    static final String[] URL_SETTINGS = {"subtitles", "sub_langs", "subdl_key", "wyzie_key",
            "subsource_key", "oscom_key", "sub_addons", "sub_sync", "sub_hi", "sub_titles",
            "sub_osv3", "sub_verify_oscom", "sub_max", "sub_verify", "sub_budget", "sub_min_acc"};

    /** base64url (no padding) JSON of {@code settings}, keeping only the names in {@link #URL_SETTINGS}. */
    public static String encodeUrlSettings(JSONObject settings) {
        try {
            JSONObject o = new JSONObject();
            for (String k : URL_SETTINGS) if (settings.has(k)) o.put(k, settings.get(k));
            return android.util.Base64.encodeToString(o.toString().getBytes(StandardCharsets.UTF_8),
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }

    static JSONObject decodeUrlSettings(String seg) {
        try {
            byte[] b = android.util.Base64.decode(seg, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING);
            JSONObject in = new JSONObject(new String(b, StandardCharsets.UTF_8));
            JSONObject o = new JSONObject();
            for (String k : URL_SETTINGS) if (in.has(k)) o.put(k, in.get(k));
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The phone's current settings, as a configured URL would carry them (to prefill the web configure page). */
    public static String currentUrlSettings(Context c) {
        try {
            JSONObject o = new JSONObject();
            java.util.Map<String, ?> all = prefs(c).getAll();
            for (String k : URL_SETTINGS) if (all.containsKey(k)) o.put(k, all.get(k));
            return encodeUrlSettings(o);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Web page (on the Jellyarr site) that builds a configured addon URL. */
    public static final String CONFIGURE_PAGE = "https://jellyarr.medram.win/addon/";

    /** The configure page, prefilled with this addon's address and the phone's settings (in the #fragment only). */
    public static String configurePageUrl(Context c) {
        String base = getLanManifestUrl(c).replace("/manifest.json", "");
        return CONFIGURE_PAGE + "#base=" + enc(base) + "&cfg=" + currentUrlSettings(c);
    }

    public static boolean isEnabled(Context c) { return prefs(c).getBoolean("enabled", false); }

    public static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean("enabled", on).apply();
        if (on) getInstance().start(c); else getInstance().stop();
    }

    public static boolean isSubtitlesEnabled(Context c) { return cfgBool(c, "subtitles", true); }

    public static void setSubtitlesEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("subtitles", on).apply(); }

    /** ISO 639-2 codes of the subtitle languages to offer, in order (e.g. "ara,eng"). Empty means every language. */
    public static String getSubtitleLangs(Context c) { return cfgStr(c, "sub_langs", "ara,eng"); }

    public static void setSubtitleLangs(Context c, String langs) {
        prefs(c).edit().putString("sub_langs", normalizeLangs(langs)).apply();
    }

    static String normalizeLangs(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        for (String part : raw.split("[,;\\s]+")) {
            String l = part.trim().toLowerCase(Locale.ROOT);
            if (l.isEmpty()) continue;
            if (l.equals("ar")) l = "ara";
            else if (l.equals("en")) l = "eng";
            if (!l.matches("[a-z]{2,3}(-[a-z]{2,4})?") || !seen.add(l)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(l);
        }
        return sb.toString();
    }

    // SubDL (free API key from the SubDL account page), searched directly from this phone.
    public static String getSubdlKey(Context c) { return cfgStr(c, "subdl_key", ""); }

    public static boolean setSubdlKey(Context c, String key) {
        String v = key == null ? "" : key.trim();
        if (!v.isEmpty() && !v.matches("[A-Za-z0-9_\\-]{10,128}")) return false;
        prefs(c).edit().putString("subdl_key", v).apply();
        return true;
    }

    public static String getWyzieKey(Context c) { return cfgStr(c, "wyzie_key", ""); }
    public static boolean setWyzieKey(Context c, String k) { return saveKey(c, "wyzie_key", k); }
    public static String getSubsourceKey(Context c) { return cfgStr(c, "subsource_key", ""); }
    public static boolean setSubsourceKey(Context c, String k) { return saveKey(c, "subsource_key", k); }
    public static String getOscomKey(Context c) { return cfgStr(c, "oscom_key", ""); }
    public static boolean setOscomKey(Context c, String k) { return saveKey(c, "oscom_key", k); }

    private static boolean saveKey(Context c, String pref, String key) {
        String v = key == null ? "" : key.trim();
        if (!v.isEmpty() && !v.matches("[A-Za-z0-9_\\-]{10,200}")) return false;
        prefs(c).edit().putString(pref, v).apply();
        return true;
    }

    /** Other Stremio subtitle addons to ask as well (SubSource, SubHero, OpenSubtitles V3+...), one address per line. */
    public static String getSubAddons(Context c) { return cfgStr(c, "sub_addons", ""); }

    public static boolean setSubAddons(Context c, String text) {
        String n = normalizeAddonList(text);
        if (n == null) return false;
        prefs(c).edit().putString("sub_addons", n).apply();
        return true;
    }

    static String normalizeAddonList(String text) {
        List<String> out = new ArrayList<>();
        for (String line : (text == null ? "" : text).split("[\\r\\n]+")) {
            String u = line.trim();
            if (u.isEmpty()) continue;
            if (u.regionMatches(true, 0, "stremio://", 0, 10)) u = "https://" + u.substring(10);
            if (!u.matches("(?i)https?://[^\\s/?#]+(/[^\\s?#]*)?")) return null;
            while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
            if (!u.toLowerCase(Locale.ROOT).endsWith("/manifest.json")) u = u + "/manifest.json";
            if (!out.contains(u)) out.add(u);
            if (out.size() > MAX_ADDONS) return null;
        }
        return String.join("\n", out);
    }

    /** Base addresses (without /manifest.json) of a saved addon list. */
    static List<String> addonBases(String saved) {
        List<String> out = new ArrayList<>();
        for (String u : (saved == null ? "" : saved).split("\n")) {
            u = u.trim();
            if (u.isEmpty()) continue;
            out.add(u.substring(0, u.length() - "/manifest.json".length()));
        }
        return out;
    }

    // iso3, alternative iso3, iso2, SubDL code, English name
    private static final String[][] LANGS = {
            {"ara", "", "ar", "AR", "arabic"}, {"eng", "", "en", "EN", "english"}, {"fre", "fra", "fr", "FR", "french"},
            {"spa", "", "es", "ES", "spanish"}, {"ger", "deu", "de", "DE", "german"}, {"ita", "", "it", "IT", "italian"},
            {"por", "", "pt", "PT", "portuguese"}, {"pob", "", "pb", "BR_PT", "brazilian"}, {"tur", "", "tr", "TR", "turkish"},
            {"rus", "", "ru", "RU", "russian"}, {"per", "fas", "fa", "FA", "persian"}, {"heb", "", "he", "HE", "hebrew"},
            {"hin", "", "hi", "HI", "hindi"}, {"ind", "", "id", "ID", "indonesian"}, {"chi", "zho", "zh", "ZH", "chinese"},
            {"jpn", "", "ja", "JA", "japanese"}, {"kor", "", "ko", "KO", "korean"}, {"dut", "nld", "nl", "NL", "dutch"},
            {"pol", "", "pl", "PL", "polish"}, {"swe", "", "sv", "SV", "swedish"}, {"ell", "gre", "el", "EL", "greek"},
            {"rum", "ron", "ro", "RO", "romanian"}, {"hun", "", "hu", "HU", "hungarian"}, {"cze", "ces", "cs", "CS", "czech"},
            {"ukr", "", "uk", "UK", "ukrainian"}, {"vie", "", "vi", "VI", "vietnamese"}, {"tha", "", "th", "TH", "thai"},
            {"ben", "", "bn", "BN", "bengali"}, {"urd", "", "ur", "UR", "urdu"}, {"bul", "", "bg", "BG", "bulgarian"},
            {"srp", "", "sr", "SR", "serbian"}, {"hrv", "", "hr", "HR", "croatian"}, {"nor", "", "no", "NO", "norwegian"},
            {"dan", "", "da", "DA", "danish"}, {"fin", "", "fi", "FI", "finnish"}, {"kur", "", "ku", "KU", "kurdish"},
    };

    /** Any spelling of a language (ara, ar, AR, Arabic, BR_PT...) as the three-letter code; null when unknown. */
    static String canonLang(String raw) {
        if (raw == null) return null;
        String l = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (l.isEmpty()) return null;
        if (l.equals("pt_br") || l.equals("br_pt") || l.startsWith("portuguese (br") || l.equals("brazilian portuguese")) return "pob";
        for (String[] row : LANGS) {
            if (l.equals(row[0]) || l.equals(row[1]) || l.equals(row[2]) || l.equals(row[3].toLowerCase(Locale.ROOT)) || l.equals(row[4])) return row[0];
        }
        return l.matches("[a-z]{3}") ? l : null;
    }

    static String subdlCode(String iso3) {
        for (String[] row : LANGS) if (row[0].equals(iso3)) return row[3];
        return null;
    }

    /** Character set old subtitle files in that language were usually saved in. */
    static String legacyCharset(String iso3) {
        if (iso3 == null) return "windows-1252";
        switch (iso3) {
            case "ara": case "per": case "urd": case "kur": return "windows-1256";
            case "heb": return "windows-1255";
            case "rus": case "ukr": case "bul": case "srp": return "windows-1251";
            case "tur": return "windows-1254";
            case "ell": return "windows-1253";
            case "chi": return "GBK";
            case "jpn": return "Shift_JIS";
            case "kor": return "EUC-KR";
            case "pol": case "cze": case "hun": case "rum": case "hrv": return "windows-1250";
            case "tha": return "windows-874";
            case "vie": return "windows-1258";
            default: return "windows-1252";
        }
    }

    // ---- subtitle options
    private static int intPref(Context c, String k, int d, int lo, int hi) {
        return Math.max(lo, Math.min(hi, cfgInt(c, k, d)));
    }

    private static boolean saveInt(Context c, String k, String text, int lo, int hi) {
        try {
            int v = Integer.parseInt(text == null ? "" : text.trim());
            if (v < lo || v > hi) return false;
            prefs(c).edit().putInt(k, v).apply();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Most subtitles offered per language. */
    public static int getSubMax(Context c) { return intPref(c, "sub_max", 12, 1, 40); }
    public static boolean setSubMax(Context c, String t) { return saveInt(c, "sub_max", t, 1, 40); }
    /** How many per language are downloaded and checked while the list is built (0 = none). */
    public static int getSubVerify(Context c) { return intPref(c, "sub_verify", 6, 0, 12); }
    public static boolean setSubVerify(Context c, String t) { return saveInt(c, "sub_verify", t, 0, 12); }
    /** Seconds the list may wait for those checks. */
    public static int getSubBudget(Context c) { return intPref(c, "sub_budget", 12, 3, 40); }
    public static boolean setSubBudget(Context c, String t) { return saveInt(c, "sub_budget", t, 3, 40); }
    /** Checked subtitles that match the video less than this many percent are hidden. */
    public static int getSubMinAcc(Context c) { return intPref(c, "sub_min_acc", 0, 0, 90); }
    public static boolean setSubMinAcc(Context c, String t) { return saveInt(c, "sub_min_acc", t, 0, 90); }

    /** "auto" shifts subtitles that are clearly out of sync, "check" only reports it, "off" never touches them. */
    public static String getSubSync(Context c) {
        String v = cfgStr(c, "sub_sync", "auto");
        return v.equals("check") || v.equals("off") ? v : "auto";
    }
    public static void setSubSync(Context c, String v) {
        prefs(c).edit().putString("sub_sync", v.equals("check") || v.equals("off") ? v : "auto").apply();
    }
    /** "any", "exclude" or "prefer" for hearing-impaired subtitles. */
    public static String getSubHi(Context c) {
        String v = cfgStr(c, "sub_hi", "any");
        return v.equals("exclude") || v.equals("prefer") ? v : "any";
    }
    public static void setSubHi(Context c, String v) {
        prefs(c).edit().putString("sub_hi", v.equals("exclude") || v.equals("prefer") ? v : "any").apply();
    }
    /** Tell Jellyfin an item was watched when a player streams it to (nearly) the end. */
    public static boolean isMarkWatched(Context c) { return cfgBool(c, "mark_watched", true); }
    public static void setMarkWatched(Context c, boolean on) { prefs(c).edit().putBoolean("mark_watched", on).apply(); }
    /** Share of the file (percent) that must have been streamed for the title to count as watched. */
    public static int getWatchedPct(Context c) { return intPref(c, "watched_pct", 90, 50, 100); }
    public static boolean setWatchedPct(Context c, String t) { return saveInt(c, "watched_pct", t, 50, 100); }
    /** Smallest stretch (MB) one connection must deliver to count: players also read a file's tail for its index. */
    public static int getWatchedMinMb(Context c) { return intPref(c, "watched_min_mb", 4, 1, 500); }
    public static boolean setWatchedMinMb(Context c, String t) { return saveInt(c, "watched_min_mb", t, 1, 500); }
    public static boolean isSubTitles(Context c) { return cfgBool(c, "sub_titles", true); }
    public static void setSubTitles(Context c, boolean on) { prefs(c).edit().putBoolean("sub_titles", on).apply(); }
    public static boolean isOsV3(Context c) { return cfgBool(c, "sub_osv3", true); }
    public static void setOsV3(Context c, boolean on) { prefs(c).edit().putBoolean("sub_osv3", on).apply(); }
    /** Checking OpenSubtitles.com results downloads them, which counts against the key's daily quota. */
    public static boolean isVerifyOscom(Context c) { return cfgBool(c, "sub_verify_oscom", false); }
    public static void setVerifyOscom(Context c, boolean on) { prefs(c).edit().putBoolean("sub_verify_oscom", on).apply(); }

    public static synchronized String getKey(Context c) {
        SharedPreferences sp = prefs(c);
        String k = sp.getString("key", null);
        if (k == null || k.length() < 16) {
            k = randomHex(12);
            sp.edit().putString("key", k).apply();
        }
        return k;
    }

    public static void regenerateKey(Context c) {
        prefs(c).edit().putString("key", randomHex(12)).apply();
    }

    /** The manifest URL to paste into an app on the home network. */
    public static String getManifestUrl(Context c) {
        return getLanManifestUrl(c);
    }

    public static String getLanManifestUrl(Context c) {
        String ip = lanIp();
        if (ip == null || ip.isEmpty()) ip = "127.0.0.1";
        return "http://" + ip + ":" + PORT + "/" + getKey(c) + "/manifest.json";
    }

    public static String getLocalManifestUrl(Context c) {
        return "http://127.0.0.1:" + PORT + "/" + getKey(c) + "/manifest.json";
    }

    /** Starts the server when the user enabled it. Safe to call repeatedly. */
    public void startIfEnabled(Context c) {
        if (c != null && isEnabled(c)) start(c);
    }

    public synchronized void start(Context c) {
        if (c != null) app = c.getApplicationContext();
        if (server != null && !server.isClosed()) return;
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT), 32);
            server = ss;
            pool = Executors.newFixedThreadPool(32, r -> {
                Thread t = new Thread(r, "Jellyarr-Bridge");
                t.setDaemon(true);
                return t;
            });
            Thread acceptor = new Thread(() -> acceptLoop(ss), "Jellyarr-Bridge-Accept");
            acceptor.setDaemon(true);
            acceptor.start();
            lastError = null;
            Log.i(TAG, "Bridge listening on :" + PORT);
        } catch (Throwable t) {
            lastError = t.getMessage();
            Log.e(TAG, "Bridge failed to start: " + t.getMessage());
            server = null;
        }
    }

    public synchronized void stop() {
        ServerSocket ss = server;
        server = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        ExecutorService p = pool;
        pool = null;
        if (p != null) p.shutdownNow();
    }

    public boolean isRunning() {
        ServerSocket ss = server;
        return ss != null && !ss.isClosed();
    }

    public String getLastError() { return lastError; }

    private void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            try {
                Socket s = ss.accept();
                ExecutorService p = pool;
                if (p == null) { s.close(); break; }
                p.execute(() -> handle(s));
            } catch (Throwable t) {
                if (!ss.isClosed()) Log.w(TAG, "accept: " + t.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private static final class Req {
        String method;
        String path;
        String host;
        String range;
        String ua = "";
        String origin = "";
        String via = "";
        boolean loopback;
    }

    // ---- activity log: what was asked and how long it took, to find out what is slow
    private final java.util.ArrayDeque<String> activity = new java.util.ArrayDeque<>();

    private void log(String line) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
        synchronized (activity) {
            activity.addFirst(t + "  " + line);
            while (activity.size() > 60) activity.removeLast();
        }
    }

    /**
     * One activity line per addon request (manifest, catalogs, streams, subtitles, plays) and per refused one, with
     * where it came from (home network or the public address). The secret key is never written.
     */
    private void logRequest(Context c, Req req, Resp resp, long ms) {
        try {
            String p = req.path == null ? "" : req.path;
            int q = p.indexOf('?');
            if (q >= 0) p = p.substring(0, q);
            if (c != null) p = p.replace("/" + getKey(c) + "/", "/…/");
            boolean addonRoute = p.endsWith("manifest.json") || p.contains("/catalog/") || p.contains("/stream/")
                    || p.contains("/subtitles/") || p.contains("/play/") || p.contains("/meta/");
            if (!addonRoute && resp.status < 400) return;
            if (p.length() > 90) p = p.substring(0, 90) + "…";
            String ua = req.ua == null ? "" : req.ua.replaceAll("[\\r\\n]", " ");
            if (ua.length() > 28) ua = ua.substring(0, 28);
            String items = "";
            if (resp.proxyUrl == null && resp.status == 200 && resp.body.length > 0 && resp.body.length < 2_000_000
                    && (p.contains("/catalog/") || p.contains("/stream/") || p.contains("/subtitles/"))) {
                try {
                    JSONObject o = new JSONObject(new String(resp.body, StandardCharsets.UTF_8));
                    for (String k : new String[]{"metas", "streams", "subtitles"}) {
                        JSONArray a = o.optJSONArray(k);
                        if (a != null) { items = "  " + a.length() + " " + k; break; }
                    }
                } catch (Throwable ignored) { }
            }
            log("[" + (req.via == null || req.via.isEmpty() ? "?" : req.via) + "] " + req.method + " " + p + " → "
                    + (resp.proxyUrl != null ? "stream" : String.valueOf(resp.status)) + items + "  " + ms + " ms"
                    + (req.origin.isEmpty() ? "" : "  · web") + (ua.isEmpty() ? "" : "  · " + ua));
        } catch (Throwable ignored) {
            // logging must never break a request
        }
    }


    /**
     * Tries a subtitle provider key ("subdl", "wyzie", "subsource", "oscom") with a search for a well-known title.
     * The key is only sent to that provider. Blocking: call it off the UI thread.
     */
    public static String testProvider(String which, String key) {
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) return "Enter a key first.";
        String imdb = "tt0133093";
        int[] st = new int[1];
        try {
            Map<String, String> h = new HashMap<>();
            String url;
            switch (which) {
                case "subdl":
                    url = subdlApi + "?api_key=" + enc(k) + "&imdb_id=" + imdb + "&type=movie&subs_per_page=1&client=jellyarr";
                    break;
                case "wyzie":
                    url = wyzieApi + "/search?id=" + imdb + "&format=srt&key=" + enc(k);
                    break;
                case "subsource":
                    h.put("X-API-Key", k);
                    url = subsourceApi + "/movies/search?searchType=imdb&imdb=" + imdb;
                    break;
                case "oscom":
                    h.put("Api-Key", k);
                    url = oscomApi + "/subtitles?imdb_id=" + imdb.substring(2) + "&type=movie";
                    break;
                default:
                    return "Unknown provider.";
            }
            h.put("Accept", "application/json");
            byte[] b = httpBytes("GET", url, h, null, 512 * 1024, st);
            String body = new String(b, StandardCharsets.UTF_8).trim();
            if (st[0] == 401 || st[0] == 403) return "Refused (HTTP " + st[0] + "): the key is not valid.";
            if (st[0] == 429) return "The key works, but its request limit is used up for now (HTTP 429).";
            if (st[0] != 200) return "The provider answered HTTP " + st[0] + ".";
            if ("subdl".equals(which)) {
                JSONObject o = new JSONObject(body);
                if (!o.optBoolean("status", false)) return "Refused: " + o.optString("error", o.optString("message", "the key is not valid"));
            }
            return "OK: the key works.";
        } catch (Throwable t) {
            return "Could not reach the provider: " + t.getMessage();
        }
    }

    /** The newest {@code max} lines, newest first. */
    public String getActivity(int max) {
        StringBuilder sb = new StringBuilder();
        synchronized (activity) {
            int n = 0;
            for (String l : activity) {
                if (n++ >= max) break;
                sb.append(l).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private String viaOf(Context c, String host) {
        String h = host == null ? "" : host.trim();
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(']') < colon) h = h.substring(0, colon);
        if (h.startsWith("192.168.") || h.startsWith("10.") || h.startsWith("172.") || h.startsWith("100.")
                || h.equals("localhost") || h.startsWith("127.")) return "lan";
        return h.isEmpty() ? "?" : "other";
    }

    private static final class Resp {
        int status = 200;
        String type = "application/json; charset=utf-8";
        byte[] body = new byte[0];
        String location;
        int maxAge = 0;
        /** When set, the body is streamed from this local URL (Range passed through) instead of {@link #body}. */
        String proxyUrl;
        Map<String, String> proxyHeaders;

        static Resp proxy(String url, Map<String, String> headers, int maxAge) {
            Resp r = new Resp();
            r.proxyUrl = url;
            r.proxyHeaders = headers;
            r.maxAge = maxAge;
            return r;
        }

        static Resp json(Object o, int maxAge) {
            Resp r = new Resp();
            r.body = o.toString().getBytes(StandardCharsets.UTF_8);
            r.maxAge = maxAge;
            return r;
        }

        static Resp text(int status, String msg) {
            Resp r = new Resp();
            r.status = status;
            r.type = "text/plain; charset=utf-8";
            r.body = msg.getBytes(StandardCharsets.UTF_8);
            return r;
        }

        static Resp redirect(String to) {
            Resp r = new Resp();
            r.status = 302;
            r.location = to;
            r.type = "text/plain";
            return r;
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(20000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            Req req = readRequest(in);
            Resp resp;
            if (req == null) return;
            Context cc = app;
            final long handledAt = System.currentTimeMillis();
            req.loopback = sock.getInetAddress() != null && sock.getInetAddress().isLoopbackAddress();
            if (cc != null) req.via = viaOf(cc, req.host);
            // a browser (Stremio Web) sends an Origin and a Mozilla user agent; native players do not
            if (!req.origin.isEmpty() && req.ua.startsWith("Mozilla")) WEB_CLIENT.set(Boolean.TRUE);
            if ("OPTIONS".equals(req.method)) {
                resp = Resp.text(204, "");
            } else if (!"GET".equals(req.method) && !"HEAD".equals(req.method)) {
                resp = Resp.text(405, "Method not allowed");
            } else {
                try {
                    resp = route(req);
                } catch (Throwable t) {
                    Log.w(TAG, "route " + req.path + ": " + t);
                    resp = Resp.text(500, "Bridge error: " + t.getMessage());
                }
            }
            logRequest(cc, req, resp, System.currentTimeMillis() - handledAt);
            if (resp.proxyUrl != null) {
                sock.setSoTimeout(0);
                pipe(sock.getOutputStream(), req, resp);
                return;
            }
            write(sock.getOutputStream(), resp, "HEAD".equals(req.method));
        } catch (Throwable t) {
            Log.d(TAG, "connection: " + t.getMessage());
        } finally {
            REQ_CFG.remove();
            WEB_CLIENT.remove();
        }
    }

    /** Set for requests from a web player: its streams must be listed as playable in a browser. */
    private static final ThreadLocal<Boolean> WEB_CLIENT = new ThreadLocal<>();

    private static Req readRequest(InputStream in) throws Exception {
        String line = readLine(in);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Req r = new Req();
        r.method = parts[0].toUpperCase(Locale.ROOT);
        r.path = parts[1];
        String h;
        int n = 0;
        while ((h = readLine(in)) != null && !h.isEmpty() && n++ < 100) {
            int c = h.indexOf(':');
            if (c <= 0) continue;
            String name = h.substring(0, c).trim();
            if (name.equalsIgnoreCase("host")) r.host = h.substring(c + 1).trim();
            else if (name.equalsIgnoreCase("range")) r.range = h.substring(c + 1).trim();
            else if (name.equalsIgnoreCase("user-agent")) r.ua = h.substring(c + 1).trim();
            else if (name.equalsIgnoreCase("origin")) r.origin = h.substring(c + 1).trim();
        }
        return r;
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new Exception("header too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private static void write(OutputStream out, Resp r, boolean head) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        sb.append("Content-Type: ").append(r.type).append("\r\n");
        sb.append("Content-Length: ").append(r.body.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: *\r\n");
        sb.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n");
        // a web player (Stremio Web) reaching a phone address is a "private network" request: browsers ask first
        sb.append("Access-Control-Allow-Private-Network: true\r\n");
        sb.append("Access-Control-Max-Age: 600\r\n");
        sb.append("Cache-Control: ").append(r.maxAge > 0 ? "max-age=" + r.maxAge : "no-store").append("\r\n");
        if (r.location != null) sb.append("Location: ").append(r.location).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (!head) out.write(r.body);
        out.flush();
    }

    private static final String[] PASS_HEADERS = {"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified"};

    /** Streams an upstream response (Jellyfin) to the client, passing Range through for seeking. */
    private void pipe(OutputStream out, Req req, Resp r) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(r.proxyUrl).openConnection();
        final long t0 = System.currentTimeMillis();
        long ttfb = -1;
        long sent = 0;
        long startPos = 0, total = -1;
        boolean marked = false;
        long lastProgress = System.currentTimeMillis();
        final Context wc = app;
        final int watchedPct = wc == null ? 90 : getWatchedPct(wc), watchedMinMb = wc == null ? 4 : getWatchedMinMb(wc);
        boolean closedEarly = false;
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(120000);
            conn.setRequestProperty("User-Agent", "Jellyarr-Bridge/1.1");
            if (req.range != null) conn.setRequestProperty("Range", req.range);
            if (r.proxyHeaders != null) {
                for (Map.Entry<String, String> e : r.proxyHeaders.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (Throwable t) {
                Log.w(TAG, "upstream " + t.getMessage());
                write(out, Resp.text(502, "The source did not answer."), "HEAD".equals(req.method));
                return;
            }
            ttfb = System.currentTimeMillis() - t0;
            String cr = conn.getHeaderField("Content-Range");
            if (code == 206 && cr != null) {
                Matcher mr = CONTENT_RANGE.matcher(cr);
                if (mr.find()) { startPos = Long.parseLong(mr.group(1)); total = Long.parseLong(mr.group(2)); }
            } else if (code == 200) {
                total = conn.getContentLengthLong();
            }
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
            boolean ranges = false;
            for (String h : PASS_HEADERS) {
                String v = conn.getHeaderField(h);
                if (v == null) continue;
                if (h.equals("Accept-Ranges")) ranges = true;
                sb.append(h).append(": ").append(v).append("\r\n");
            }
            if (!ranges && (code == 200 || code == 206)) sb.append("Accept-Ranges: bytes\r\n");
            sb.append("Access-Control-Allow-Origin: *\r\n");
            sb.append("Access-Control-Allow-Headers: *\r\n");
            sb.append("Access-Control-Allow-Private-Network: true\r\n");
            sb.append("Cache-Control: ").append(r.maxAge > 0 ? "max-age=" + r.maxAge : "no-store").append("\r\n");
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            if ("HEAD".equals(req.method) || in == null) return;
            byte[] buf = new byte[64 * 1024];
            int n;
            try {
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    sent += n;
                    // mark as soon as the last 10 % is reached, not only when the player closes the connection
                    if (!marked && watchedToEnd(startPos, sent, total, watchedPct, watchedMinMb)) { marked = true; markWatched(r.proxyUrl); }
                    // where the player is, in Jellyfin's "continue watching" (and for the app's live Trakt scrobble)
                    if (!marked && sent >= 4L * 1024 * 1024 && System.currentTimeMillis() - lastProgress > PROGRESS_EVERY_MS) {
                        lastProgress = System.currentTimeMillis();
                        reportProgress(r.proxyUrl, startPos + sent, total);
                    }
                }
                out.flush();
            } catch (java.io.IOException e) {
                closedEarly = true; // the player closed the connection (seeking, stopping)
            }
        } finally {
            conn.disconnect();
            if (!marked && watchedToEnd(startPos, sent, total, watchedPct, watchedMinMb)) markWatched(r.proxyUrl);
            else if (!marked && sent >= 4L * 1024 * 1024) reportProgress(r.proxyUrl, startPos + sent, total);
            if (r.proxyUrl.contains("/Videos/") && r.proxyUrl.contains("/stream") && (sent > 256 * 1024 || ttfb > 3000)) {
                long ms = Math.max(1, System.currentTimeMillis() - t0);
                String rate = sent > 256 * 1024 ? String.format(Locale.US, " %.1f Mbit/s", sent * 8.0 / 1000.0 / ms) : "";
                log(String.format(Locale.US, "video via=%s  first byte %s  %s sent in %.1fs%s%s", req.via,
                        ttfb < 0 ? "-" : ttfb + "ms", human(sent), ms / 1000.0, rate, closedEarly ? "  (player closed)" : ""));
            }
        }
    }

    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-\\d+/(\\d+)");
    private static final Pattern VIDEO_ITEM = Pattern.compile("/Videos/([0-9a-fA-F-]{8,40})/stream");

    /**
     * True when one connection delivered a real stretch of the video (4 MB or more: players also read the last
     * bytes of a file for its index, which must not count) and ended within the last 10 % of the file.
     */
    static boolean watchedToEnd(long startPos, long sent, long total) {
        return watchedToEnd(startPos, sent, total, 90, 4);
    }

    static boolean watchedToEnd(long startPos, long sent, long total, int pct, int minMb) {
        return total > 0 && sent >= minMb * 1024L * 1024 && startPos + sent >= total * (pct / 100.0);
    }

    /** Marks the Jellyfin item behind a /Videos/<id>/stream URL as played, in the background. Never throws. */
    private void markWatched(final String proxyUrl) {
        final Context c = app;
        final ExecutorService p = pool;
        if (c == null || p == null || !isMarkWatched(c)) return;
        Matcher m = VIDEO_ITEM.matcher(proxyUrl);
        if (!m.find()) return;
        final String id = m.group(1);
        try {
            p.execute(() -> {
                try {
                    String token = jfToken(c);
                    HttpURLConnection w = (HttpURLConnection) new URL(JF + "/Users/" + userId(c) + "/PlayedItems/" + id).openConnection();
                    w.setRequestMethod("POST");
                    w.setConnectTimeout(5000);
                    w.setReadTimeout(10000);
                    w.setRequestProperty("X-Emby-Token", token);
                    w.setRequestProperty("Authorization", jfAuthHeader(token));
                    int code = w.getResponseCode();
                    w.disconnect();
                    log("watched: marked in Jellyfin (HTTP " + code + ")");
                } catch (Throwable t) {
                    Log.w(TAG, "mark watched: " + t.getMessage());
                }
            });
        } catch (Throwable ignored) {}
    }

    /**
     * Jellyfin 10.11 can refuse the old X-Emby-Token header (EnableLegacyAuthorization off): every request also
     * carries the Authorization header Jellyfin always accepts.
     */
    static String jfAuthHeader(String token) {
        return "MediaBrowser Client=\"Jellyarr Bridge\", Device=\"Android\", DeviceId=\"jellyarr-bridge\", Version=\"1.0\", Token=\"" + token + "\"";
    }

    static void jfAuth(Map<String, String> h, String token) {
        h.put("X-Emby-Token", token);
        h.put("Authorization", jfAuthHeader(token));
    }

    static final long PROGRESS_EVERY_MS = 30_000L;
    private final Map<String, Long> runtimeTicks = new java.util.concurrent.ConcurrentHashMap<>();

    /** Position (ticks) of byte {@code pos} of a {@code total}-byte file that lasts {@code runtime} ticks. */
    static long positionTicks(long pos, long total, long runtime) {
        if (total <= 0 || runtime <= 0 || pos <= 0) return 0;
        return (long) (runtime * Math.min(1.0, pos / (double) total));
    }

    /**
     * Saves the playback position of the Jellyfin item behind a /Videos/<id>/stream URL (and "played just now"), so
     * Jellyfin's "continue watching" follows Stremio / Nuvio and the app can scrobble the play to Trakt. In the
     * background; never throws. The position is estimated from the bytes the player has read.
     */
    private void reportProgress(final String proxyUrl, final long pos, final long total) {
        final Context c = app;
        final ExecutorService p = pool;
        if (c == null || p == null || !isMarkWatched(c) || total <= 0) return;
        Matcher m = VIDEO_ITEM.matcher(proxyUrl);
        if (!m.find()) return;
        final String id = m.group(1);
        try {
            p.execute(() -> {
                try {
                    String uid = userId(c);
                    Long rt = runtimeTicks.get(id);
                    if (rt == null) {
                        rt = new JSONObject(jfGet(c, "/Users/" + uid + "/Items/" + id)).optLong("RunTimeTicks", 0);
                        runtimeTicks.put(id, rt);
                    }
                    long ticks = positionTicks(pos, total, rt);
                    if (ticks <= 0) return;
                    java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
                    f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                    byte[] body = new JSONObject().put("PlaybackPositionTicks", ticks)
                            .put("LastPlayedDate", f.format(new java.util.Date())).toString().getBytes(StandardCharsets.UTF_8);
                    HttpURLConnection w = (HttpURLConnection) new URL(JF + "/UserItems/" + id + "/UserData?userId=" + uid).openConnection();
                    w.setRequestMethod("POST");
                    w.setConnectTimeout(5000);
                    w.setReadTimeout(10000);
                    String token = jfToken(c);
                    w.setRequestProperty("X-Emby-Token", token);
                    w.setRequestProperty("Authorization", jfAuthHeader(token));
                    w.setRequestProperty("Content-Type", "application/json");
                    w.setDoOutput(true);
                    try (OutputStream o = w.getOutputStream()) { o.write(body); }
                    int code = w.getResponseCode();
                    w.disconnect();
                    if (code >= 400) log("progress: Jellyfin HTTP " + code);
                } catch (Throwable t) {
                    Log.w(TAG, "progress: " + t.getMessage());
                }
            });
        } catch (Throwable ignored) {}
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 429: return "Too Many Requests";
            case 302: return "Found";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 416: return "Range Not Satisfiable";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }

    // ------------------------------------------------------------------ routing

    private Resp route(Req req) throws Exception {
        Context c = app;
        if (c == null) return Resp.text(503, "Not ready");
        String path = req.path;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (path.equals("/health")) return Resp.text(200, "ok");

        if (path.startsWith("/jellyfin/subtitles/")) return jellyfinSubtitles(c, req, path, q >= 0 ? req.path.substring(q + 1) : "");

        String key = getKey(c);
        String prefix = "/" + key + "/";
        if (!path.startsWith(prefix)) return Resp.text(404, "Not found");
        String rest = path.substring(prefix.length());
        // Configured URL: /<key>/c/<settings>/... carries its own settings, and every link it hands out keeps them.
        String cfgPart = "";
        if (rest.startsWith("c/")) {
            int slash = rest.indexOf('/', 2);
            String seg = slash < 0 ? rest.substring(2) : rest.substring(2, slash);
            JSONObject cfg = decodeUrlSettings(seg);
            if (cfg == null) return Resp.text(400, "Invalid addon settings in the URL. Configure the addon again.");
            REQ_CFG.set(cfg);
            cfgPart = "/c/" + seg;
            rest = slash < 0 ? "" : rest.substring(slash + 1);
        }
        String self = "http://" + publicHost(req.host) + ":" + PORT + "/" + key + cfgPart;

        if (rest.equals("manifest.json")) return Resp.json(manifest(c), 0);
        if (rest.equals("configure")) {
            // Stremio's "Configure" button: the web page on the Jellyarr site, prefilled (fragment only, never sent).
            JSONObject cur = REQ_CFG.get();
            String base = self.replace(cfgPart, "");
            return Resp.redirect(CONFIGURE_PAGE + "#base=" + enc(base) + "&cfg="
                    + (cur != null ? encodeUrlSettings(cur) : currentUrlSettings(c)));
        }
        if (rest.isEmpty()) return Resp.text(200, "Jellyarr Bridge: add " + self + "/manifest.json to Stremio or Nuvio.");

        String[] seg = rest.split("/");
        if (seg.length >= 2 && seg[0].equals("jf")) return jf(c, seg, q >= 0 ? req.path.substring(q + 1) : "");
        if (seg.length == 3 && seg[0].equals("sub") && seg[1].equals("t")) return subFile(c, seg[2]);
        if (seg.length < 3) return Resp.text(404, "Not found");
        String resource = seg[0];
        String type = seg[1];
        String id = dec(stripJson(seg[2]));
        String extraRaw = seg.length >= 4 ? stripJson(seg[3]) : "";
        String extra = dec(extraRaw);

        switch (resource) {
            case "catalog": return Resp.json(catalog(c, type, id, extra, extraRaw, self), 60);
            case "meta": return Resp.json(meta(c, type, id, self), 60);
            case "stream": return Resp.json(streams(c, type, id, self), 0);
            case "subtitles": return Resp.json(subtitles(c, type, id, extraRaw, self), 0);
            default: return Resp.text(404, "Not found");
        }
    }

    /** Set while Jellyfin's own subtitle search asks (through the Jellyarr plugin): the one language it wants. */
    private static final ThreadLocal<List<String>> LANG_OVERRIDE = new ThreadLocal<>();
    /** Set for that search too: Jellyfin's own existing subtitles are not offered back to Jellyfin. */
    private static final ThreadLocal<Boolean> NO_LOCAL_SUBS = new ThreadLocal<>();

    /**
     * Subtitle search for the Jellyarr plugin inside Jellyfin: {@code /jellyfin/subtitles/<movie|series>/<imdb[:s:e]>.json
     * ?lang=eng&filename=...}. Same sources, ranking and answers as the Stremio route, for one language, and the
     * links in the answer point at this phone. Answered only to apps on this phone (the plugin runs there), so it
     * needs no key and no key has to be copied into Jellyfin.
     */
    private Resp jellyfinSubtitles(Context c, Req req, String path, String query) throws Exception {
        if (!req.loopback) return Resp.text(403, "This route is for apps on this phone.");
        String[] seg = path.substring("/jellyfin/subtitles/".length()).split("/");
        if (seg.length != 2) return Resp.text(404, "Not found");
        String type = seg[0];
        String id = dec(stripJson(seg[1]));
        if (!(type.equals("movie") || type.equals("series")) || !STREMIO_ID.matcher(id).matches()) return Resp.text(400, "Bad title");
        Map<String, String> q = parseExtra(query);
        List<String> langs = new ArrayList<>();
        String canon = canonLang(q.get("lang") == null ? null : dec(q.get("lang")));
        if (canon != null) langs.add(canon);
        String filename = q.get("filename") == null ? "" : dec(q.get("filename")).replace('&', ' ').replace('=', ' ');
        String extra = filename.isEmpty() ? "" : "filename=" + enc(filename);
        String self = "http://127.0.0.1:" + PORT + "/" + getKey(c);
        LANG_OVERRIDE.set(langs);
        NO_LOCAL_SUBS.set(Boolean.TRUE);
        try {
            return Resp.json(subtitles(c, type, id, extra, self), 0);
        } finally {
            LANG_OVERRIDE.remove();
            NO_LOCAL_SUBS.remove();
        }
    }

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_\\-]{1,64}");
    private static final Pattern SUB_FILE = Pattern.compile("^(\\d{1,3})\\.(srt|vtt|ass)$");
    private static final Pattern MAX_H = Pattern.compile("(?:^|&)maxHeight=(\\d{2,4})(?:&|$)");

    /**
     * Jellyfin through the bridge: video, subtitle and image routes only, authenticated here so the token
     * never appears in a URL and port 8096 never has to be reachable from outside.
     */
    private Resp jf(Context c, String[] seg, String query) throws Exception {
        if (seg.length < 4) return Resp.text(404, "Not found");
        String token;
        try {
            token = jfToken(c);
        } catch (Throwable t) {
            return Resp.text(503, "Jellyfin is not available.");
        }
        Map<String, String> h = new HashMap<>();
        jfAuth(h, token);
        String item = seg[2];
        if (!SAFE_ID.matcher(item).matches()) return Resp.text(404, "Not found");
        switch (seg[1]) {
            case "video": {
                String ms = dec(seg[3]);
                if (seg.length != 4 || !SAFE_ID.matcher(ms).matches()) return Resp.text(404, "Not found");
                return Resp.proxy(JF + "/Videos/" + item + "/stream?static=true&MediaSourceId=" + enc(ms), h, 0);
            }
            case "sub": {
                if (seg.length != 5) return Resp.text(404, "Not found");
                String ms = dec(seg[3]);
                Matcher m = SUB_FILE.matcher(seg[4]);
                if (!SAFE_ID.matcher(ms).matches() || !m.matches()) return Resp.text(404, "Not found");
                return Resp.proxy(JF + "/Videos/" + item + "/" + ms + "/Subtitles/" + m.group(1) + "/0/Stream." + m.group(2), h, 0);
            }
            case "img": {
                String kind = seg[3];
                if (seg.length != 4 || !(kind.equals("Primary") || kind.equals("Backdrop") || kind.equals("Logo") || kind.equals("Thumb"))) {
                    return Resp.text(404, "Not found");
                }
                Matcher mh = MAX_H.matcher(query);
                String maxH = mh.find() ? mh.group(1) : "450";
                return Resp.proxy(JF + "/Items/" + item + "/Images/" + kind + "?maxHeight=" + maxH + "&quality=90", h, 86400);
            }
            default:
                return Resp.text(404, "Not found");
        }
    }

    private static String stripJson(String s) {
        return s.endsWith(".json") ? s.substring(0, s.length() - 5) : s;
    }

    /**
     * Host the client used to reach us, kept as is: an app on this phone that installed the addon through
     * 127.0.0.1 must get 127.0.0.1 links back (some players only accept cleartext links to localhost, and a LAN
     * address is unreachable when the phone is off Wi-Fi). Only a request without a Host header falls back to the
     * LAN address.
     */
    static String publicHost(String hostHeader, String lanIp) {
        String h = hostHeader == null ? "" : hostHeader.trim();
        if (h.startsWith("[")) {
            int e = h.indexOf(']');
            h = e > 0 ? h.substring(0, e + 1) : h;
        } else {
            int colon = h.lastIndexOf(':');
            if (colon > 0) h = h.substring(0, colon);
        }
        if (h.isEmpty()) return lanIp != null && !lanIp.isEmpty() ? lanIp : "127.0.0.1";
        return h;
    }

    private static String publicHost(String hostHeader) {
        return publicHost(hostHeader, lanIp());
    }

    // ------------------------------------------------------------------ manifest

    private JSONObject manifest(Context c) throws Exception {
        JSONObject m = new JSONObject();
        m.put("id", "app.jellyarr.bridge");
        m.put("version", "1.4.0");
        m.put("name", "Jellyarr");
        m.put("description", "Your Jellyfin library and subtitles in one addon.");
        m.put("logo", "https://raw.githubusercontent.com/MedRAM-RAM/Jellyarr/main/art/jellyarr_logo_v11-1_dark_192.png");
        m.put("types", new JSONArray().put("movie").put("series"));
        m.put("idPrefixes", new JSONArray().put("tt").put("jellyarr:"));

        JSONArray types = new JSONArray().put("movie").put("series");
        JSONArray prefixes = new JSONArray().put("tt").put("jellyarr:");
        JSONArray resources = new JSONArray();
        resources.put("catalog");
        resources.put(new JSONObject().put("name", "meta").put("types", types).put("idPrefixes", prefixes));
        resources.put(new JSONObject().put("name", "stream").put("types", types).put("idPrefixes", prefixes));
        if (isSubtitlesEnabled(c)) {
            resources.put(new JSONObject().put("name", "subtitles").put("types", types).put("idPrefixes", prefixes));
        }
        m.put("resources", resources);

        JSONArray catalogs = new JSONArray();
        catalogs.put(catalogDef("movie", "jellyarr-movies", tr("Jellyfin Movies"), null, true));
        catalogs.put(catalogDef("series", "jellyarr-series", tr("Jellyfin Series"), null, true));
        m.put("catalogs", catalogs);
        m.put("behaviorHints", new JSONObject().put("configurable", true).put("configurationRequired", false));
        return m;
    }

    private static JSONObject catalogDef(String type, String id, String name, String[] genres, boolean search) throws Exception {
        return catalogDef(type, id, name, genres, search, false);
    }

    private static JSONObject catalogDef(String type, String id, String name, String[] genres, boolean search, boolean genreRequired) throws Exception {
        JSONArray extra = new JSONArray();
        if (genres != null) {
            JSONArray opts = new JSONArray();
            for (String g : genres) opts.put(g);
            extra.put(new JSONObject().put("name", "genre").put("isRequired", genreRequired).put("options", opts));
        }
        if (search) extra.put(new JSONObject().put("name", "search").put("isRequired", false));
        extra.put(new JSONObject().put("name", "skip").put("isRequired", false));
        return new JSONObject().put("type", type).put("id", id).put("name", name).put("extra", extra);
    }

    // ------------------------------------------------------------------ Jellyfin

    private String jfToken(Context c) throws Exception {
        return host().jellyfinToken(c);
    }

    private String jfGet(Context c, String pathAndQuery) throws Exception {
        String token = jfToken(c);
        HttpURLConnection conn = (HttpURLConnection) new URL(JF + pathAndQuery).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("X-Emby-Token", token);
        conn.setRequestProperty("Authorization", jfAuthHeader(token));
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("Jellyfin HTTP " + code + " for " + pathAndQuery);
        try (InputStream in = conn.getInputStream()) {
            return new String(readAll(in, 32 * 1024 * 1024), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    private String userId(Context c) throws Exception {
        String u = jfUserId;
        if (u != null) return u;
        JSONArray users = new JSONArray(jfGet(c, "/Users"));
        String first = null;
        for (int i = 0; i < users.length(); i++) {
            JSONObject o = users.getJSONObject(i);
            if (first == null) first = o.optString("Id", null);
            JSONObject pol = o.optJSONObject("Policy");
            if (pol != null && pol.optBoolean("IsAdministrator")) { first = o.optString("Id"); break; }
        }
        if (first == null) throw new Exception("No Jellyfin user");
        jfUserId = first;
        return first;
    }

    /** "name|year" (normalised) -> Jellyfin item ids, for titles that carry no IMDb id in Jellyfin. */
    private volatile Map<String, List<String>> nameToItems = Collections.emptyMap();
    private final java.util.concurrent.atomic.AtomicBoolean indexRefreshing = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * imdb id -> Jellyfin item ids (movies and series). Rebuilt every few minutes, but a stale copy is returned at
     * once while the new one is built in the background: a big library takes a while to list on a phone, and a
     * TV would give up waiting for the addon.
     */
    private Map<String, List<String>> imdbIndex(Context c) throws Exception {
        long now = System.currentTimeMillis();
        if (indexBuiltAt > 0 && now - indexBuiltAt < INDEX_TTL_MS) return imdbToItems;
        if (indexBuiltAt > 0) {
            if (indexRefreshing.compareAndSet(false, true)) {
                fetchPool.submit(() -> {
                    try { buildIndex(c); } catch (Throwable t) { Log.w(TAG, "index refresh: " + t.getMessage()); }
                    finally { indexRefreshing.set(false); }
                });
            }
            return imdbToItems;
        }
        synchronized (this) {
            if (indexBuiltAt > 0) return imdbToItems;
            return buildIndex(c);
        }
    }

    private Map<String, List<String>> buildIndex(Context c) throws Exception {
        String uid = userId(c);
        Map<String, List<String>> map = new HashMap<>();
        Map<String, List<String>> names = new HashMap<>();
        int start = 0, page = 400;
        while (true) {
            JSONObject res = new JSONObject(jfGet(c, "/Users/" + uid + "/Items?IncludeItemTypes=Movie,Series&Recursive=true"
                    + "&Fields=ProviderIds,ProductionYear&EnableImages=false&EnableUserData=false&SortBy=SortName"
                    + "&StartIndex=" + start + "&Limit=" + page));
            JSONArray items = res.optJSONArray("Items");
            if (items == null || items.length() == 0) break;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                String imdb = imdbOf(it);
                if (imdb != null) {
                    List<String> l = map.get(imdb);
                    if (l == null) { l = new ArrayList<>(); map.put(imdb, l); }
                    l.add(it.optString("Id"));
                }
                // every title also by name + year, to find those whose Jellyfin entry has no IMDb id
                String key = nameKey(it.optString("Name"), it.optInt("ProductionYear", 0));
                if (key != null) {
                    List<String> l = names.get(key);
                    if (l == null) { l = new ArrayList<>(); names.put(key, l); }
                    l.add(it.optString("Id"));
                }
            }
            start += items.length();
            if (items.length() < page) break;
        }
        nameToItems = names;
        imdbToItems = map;
        indexBuiltAt = System.currentTimeMillis();
        return map;
    }

    static String nameKey(String name, int year) {
        if (name == null) return null;
        String n = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
        return n.isEmpty() ? null : n + "|" + year;
    }

    /** First four digits of a Cinemeta "releaseInfo" / "year" ("2019", "2019-2023"), 0 when none. */
    static int yearOf(String s) {
        if (s == null) return 0;
        Matcher m = Pattern.compile("(19|20)\\d\\d").matcher(s);
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    /**
     * The library items for an IMDb id: by the id when Jellyfin has it, else by the title and year Cinemeta gives
     * for that id (library entries without an IMDb id would otherwise never show a stream). Null when none.
     */
    private List<String> itemsFor(Context c, String type, String imdb) throws Exception {
        List<String> ids = imdbIndex(c).get(imdb);
        if (ids != null && !ids.isEmpty()) return ids;
        if (imdb == null || !imdb.startsWith("tt") || nameToItems.isEmpty()) return ids;
        JSONObject cm = cinemeta("series".equals(type) ? "series" : "movie", imdb);
        if (cm == null) return ids;
        int year = yearOf(cm.optString("year", cm.optString("releaseInfo", "")));
        String key = nameKey(cm.optString("name"), year);
        List<String> byName = key == null ? null : nameToItems.get(key);
        return byName != null ? byName : ids;
    }

    private static String imdbOf(JSONObject item) {
        JSONObject p = item.optJSONObject("ProviderIds");
        if (p == null) return null;
        String v = p.optString("Imdb", p.optString("IMDB", ""));
        return v.startsWith("tt") ? v : null;
    }

    private static String jfImage(String self, String itemId, String kind, int maxH) {
        return self + "/jf/img/" + itemId + "/" + kind + "?maxHeight=" + maxH;
    }

    private JSONObject catalog(Context c, String type, String id, String extra, String extraRaw, String self) throws Exception {
        JSONArray metas = new JSONArray();
        String jfType;
        if ("jellyarr-movies".equals(id) && "movie".equals(type)) jfType = "Movie";
        else if ("jellyarr-series".equals(id) && "series".equals(type)) jfType = "Series";
        else return new JSONObject().put("metas", metas);

        Map<String, String> ex = parseExtra(extra);
        int skip = 0;
        try { skip = Integer.parseInt(ex.getOrDefault("skip", "0")); } catch (Throwable ignored) {}
        String search = ex.get("search");

        StringBuilder q = new StringBuilder("/Users/").append(userId(c)).append("/Items?IncludeItemTypes=").append(jfType)
                .append("&Recursive=true&Fields=ProviderIds,Overview,Genres,ProductionYear&EnableUserData=false")
                .append("&StartIndex=").append(skip).append("&Limit=").append(PAGE);
        if (search != null && !search.isEmpty()) {
            q.append("&SearchTerm=").append(enc(search)).append("&SortBy=SortName");
        } else {
            q.append("&SortBy=DateCreated,SortName&SortOrder=Descending");
        }
        JSONObject res = new JSONObject(jfGet(c, q.toString()));
        JSONArray items = res.optJSONArray("Items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) metas.put(preview(items.getJSONObject(i), type, self));
        }
        return new JSONObject().put("metas", metas);
    }

    private static Map<String, String> parseExtra(String extra) {
        Map<String, String> m = new HashMap<>();
        if (extra == null || extra.isEmpty()) return m;
        for (String part : extra.split("&")) {
            int e = part.indexOf('=');
            if (e > 0) m.put(part.substring(0, e), part.substring(e + 1));
        }
        return m;
    }

    private JSONObject preview(JSONObject it, String type, String self) throws Exception {
        String itemId = it.optString("Id");
        String imdb = imdbOf(it);
        JSONObject m = new JSONObject();
        m.put("id", imdb != null ? imdb : "jellyarr:" + itemId);
        m.put("type", type);
        m.put("name", it.optString("Name"));
        m.put("poster", jfImage(self, itemId, "Primary", 450));
        m.put("background", jfImage(self, itemId, "Backdrop", 720));
        int year = it.optInt("ProductionYear", 0);
        if (year > 0) m.put("releaseInfo", String.valueOf(year));
        String ov = it.optString("Overview", "");
        if (!ov.isEmpty()) m.put("description", ov);
        JSONArray g = it.optJSONArray("Genres");
        if (g != null) m.put("genres", g);
        return m;
    }

    private static final String LOCAL_BADGE = "📁 In your Jellyfin library";

    private boolean isLocal(Context c, String imdb) {
        try {
            return imdb != null && imdbIndex(c).containsKey(imdb);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void badge(JSONObject meta) throws Exception {
        String d = meta.optString("description", "");
        meta.put("description", d.isEmpty() ? LOCAL_BADGE : LOCAL_BADGE + "\n\n" + d);
    }

    private JSONObject meta(Context c, String type, String id, String self) throws Exception {
        if (id.startsWith("tt")) {
            String imdb = id.split(":")[0];
            // A title in the Jellyfin library is described by Jellyfin (its names, posters and episodes), so it
            // looks the same as in Jellyfin; Cinemeta is used only for titles that are not in the library.
            JSONObject local = null;
            try { local = jellyfinMetaForImdb(c, type, imdb, self); } catch (Throwable t) { Log.w(TAG, "Jellyfin meta failed: " + t.getMessage()); }
            if (local != null) return new JSONObject().put("meta", local);
            JSONObject cm = cinemeta(type, imdb);
            if (cm == null) return new JSONObject().put("meta", JSONObject.NULL);
            JSONObject m = new JSONObject(cm.toString());
            m.put("id", imdb);
            m.put("type", type);
            if (isLocal(c, imdb)) badge(m);
            return new JSONObject().put("meta", m);
        }
        if (!id.startsWith("jellyarr:")) return new JSONObject().put("meta", JSONObject.NULL);
        String itemId = id.substring("jellyarr:".length());
        String uid = userId(c);
        JSONObject it = new JSONObject(jfGet(c, "/Users/" + uid + "/Items/" + enc(itemId)));
        JSONObject m = preview(it, type, self);
        m.put("id", id);
        if ("Series".equals(it.optString("Type"))) {
            JSONObject eps = new JSONObject(jfGet(c, "/Shows/" + enc(itemId) + "/Episodes?userId=" + uid + "&Fields=Overview,PremiereDate"));
            JSONArray arr = eps.optJSONArray("Items");
            JSONArray videos = new JSONArray();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject e = arr.getJSONObject(i);
                    JSONObject v = new JSONObject();
                    v.put("id", "jellyarr:" + e.optString("Id"));
                    v.put("title", e.optString("Name"));
                    v.put("season", e.optInt("ParentIndexNumber", 0));
                    v.put("episode", e.optInt("IndexNumber", 0));
                    String rel = e.optString("PremiereDate", "");
                    v.put("released", rel.isEmpty() ? "1970-01-01T00:00:00.000Z" : rel);
                    v.put("thumbnail", jfImage(self, e.optString("Id"), "Primary", 300));
                    String ov = e.optString("Overview", "");
                    if (!ov.isEmpty()) v.put("overview", ov);
                    videos.put(v);
                }
            }
            m.put("videos", videos);
        }
        return new JSONObject().put("meta", m);
    }

    /**
     * Meta of a library title, from Jellyfin: name, posters, overview, genres, rating, runtime and, for a series,
     * the episodes in the library (ids "tt..:season:episode", so other addons' streams and the subtitles still match).
     * Episodes Jellyfin does not have yet are appended from Cinemeta so they can still be streamed. Null when the
     * title is not in the library.
     */
    private JSONObject jellyfinMetaForImdb(Context c, String type, String imdb, String self) throws Exception {
        List<String> ids = itemsFor(c, type, imdb);
        if (ids == null || ids.isEmpty()) return null;
        String uid = userId(c);
        String wantType = "series".equals(type) ? "Series" : "Movie";
        JSONObject it = null;
        for (String itemId : ids) {
            JSONObject x = new JSONObject(jfGet(c, "/Users/" + uid + "/Items/" + enc(itemId)));
            if (wantType.equals(x.optString("Type"))) { it = x; break; }
        }
        if (it == null) return null;
        String itemId = it.optString("Id");
        JSONObject m = preview(it, type, self);
        m.put("id", imdb);
        JSONObject tags = it.optJSONObject("ImageTags");
        if (tags != null && tags.has("Logo")) m.put("logo", jfImage(self, itemId, "Logo", 200));
        double rating = it.optDouble("CommunityRating", 0);
        if (rating > 0) m.put("imdbRating", String.format(Locale.US, "%.1f", rating));
        long ticks = it.optLong("RunTimeTicks", 0);
        if (ticks > 0) m.put("runtime", (ticks / 600000000L) + " min");
        badge(m);
        if (!"Series".equals(wantType)) return m;

        JSONObject eps = new JSONObject(jfGet(c, "/Shows/" + enc(itemId) + "/Episodes?userId=" + uid + "&Fields=Overview,PremiereDate"));
        JSONArray arr = eps.optJSONArray("Items");
        JSONArray videos = new JSONArray();
        java.util.Set<String> have = new java.util.HashSet<>();
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject e = arr.getJSONObject(i);
            int season = e.optInt("ParentIndexNumber", 0), episode = e.optInt("IndexNumber", 0);
            if (episode <= 0) continue;
            String vid = imdb + ":" + season + ":" + episode;
            if (!have.add(vid)) continue;
            JSONObject v = new JSONObject();
            v.put("id", vid);
            v.put("title", e.optString("Name"));
            v.put("season", season);
            v.put("episode", episode);
            String rel = e.optString("PremiereDate", "");
            v.put("released", rel.isEmpty() ? "1970-01-01T00:00:00.000Z" : rel);
            v.put("thumbnail", jfImage(self, e.optString("Id"), "Primary", 300));
            String ov = e.optString("Overview", "");
            if (!ov.isEmpty()) v.put("overview", ov);
            videos.put(v);
        }
        JSONObject cm = cinemeta(type, imdb);
        JSONArray cv = cm == null ? null : cm.optJSONArray("videos");
        for (int i = 0; cv != null && i < cv.length(); i++) {
            JSONObject v = cv.optJSONObject(i);
            if (v == null) continue;
            String vid = imdb + ":" + v.optInt("season") + ":" + v.optInt("episode");
            if (have.add(vid)) videos.put(new JSONObject(v.toString()).put("id", vid));
        }
        m.put("videos", videos);
        return m;
    }

    // ------------------------------------------------------------------ streams

    /**
     * A stream's text goes in "description" only. Stremio's core reads "title" as another name for "description"
     * and refuses a stream that carries both, which emptied the whole list in Stremio (Nuvio accepts either).
     */
    static void putStreamText(JSONObject stream, String text) throws Exception {
        stream.remove("title");
        stream.put("description", text);
    }

    private JSONObject streams(Context c, String type, String id, String self) throws Exception {
        warmSubtitles(c, type, id);
        JSONArray out = new JSONArray();
        if (id.startsWith("jellyarr:")) {
            safeAddLocal(c, out, id.substring("jellyarr:".length()), self);
            return new JSONObject().put("streams", out);
        }
        String[] p = id.split(":");
        String imdb = p[0];
        int season = p.length >= 3 ? parseInt(p[1]) : -1;
        int episode = p.length >= 3 ? parseInt(p[2]) : -1;
        final long t0 = System.currentTimeMillis();

        // Local files first
        try {
            List<String> ids = itemsFor(c, type, imdb);
            if (ids != null) {
                for (String itemId : ids) {
                    if ("series".equals(type) && season >= 0) {
                        String ep = findEpisode(c, itemId, season, episode);
                        if (ep != null) safeAddLocal(c, out, ep, self);
                    } else {
                        safeAddLocal(c, out, itemId, self);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "local streams: " + t.getMessage());
        }

        log(String.format(Locale.US, "streams %s  local %d (%dms)", id, out.length(), System.currentTimeMillis() - t0));

        return new JSONObject().put("streams", out);
    }

    private static final Pattern STREMIO_ID = Pattern.compile("^tt\\d+(:\\d+:\\d+)?$");

    /** Set while a search only warms the cache: its results are discarded, so it must not register download links. */
    private static final ThreadLocal<Boolean> WARM = new ThreadLocal<>();

    /**
     * While the player is still picking a stream, ask the key-based subtitle sources about this title. Their answers
     * are cached by address, so when the player asks for subtitles a moment later they are already here.
     */
    private void warmSubtitles(Context c, String type, String id) {
        try {
            if (!isSubtitlesEnabled(c) || !STREMIO_ID.matcher(id).matches() || !("movie".equals(type) || "series".equals(type))) return;
            final String[] p = id.split(":");
            final boolean series = "series".equals(type) && p.length >= 3;
            final int season = series ? parseInt(p[1]) : -1, episode = series ? parseInt(p[2]) : -1;
            final List<String> wanted = new ArrayList<>();
            for (String l : getSubtitleLangs(c).split(",")) {
                String canon = canonLang(l);
                if (canon != null && !wanted.contains(canon)) wanted.add(canon);
            }
            final String key = getSubdlKey(c), wk = getWyzieKey(c), sk = getSubsourceKey(c);
            List<Callable<List<Sub>>> jobs = new ArrayList<>();
            if (!key.isEmpty()) jobs.add(() -> subdlSubs(key, p[0], series, season, episode, wanted, ""));
            if (!wk.isEmpty()) jobs.add(() -> wyzieSubs(wk, p[0], series, season, episode, wanted, ""));
            if (!sk.isEmpty()) jobs.add(() -> subsourceSubs(sk, p[0], series, season, episode, wanted, ""));
            for (final Callable<List<Sub>> j : jobs) {
                fetchPool.submit(() -> {
                    WARM.set(Boolean.TRUE);
                    try { j.call(); } catch (Throwable ignored) { } finally { WARM.remove(); }
                });
            }
        } catch (Throwable ignored) {
            // warming is only an optimisation
        }
    }
    private final ExecutorService fetchPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "Jellyarr-Bridge-Fetch");
        t.setDaemon(true);
        return t;
    });

    /** One subtitle candidate from any source. */
    private static final class Sub {
        String id, url, lang, name;
        int score;
        int source; // 0 SubDL/Wyzie/SubSource/OpenSubtitles.com, 1 OpenSubtitles v3, 2 other addons
        String provider = "";
        boolean hi;
        boolean trusted;     // matched the exact file by hash
        SubRef ref;
        Verdict verdict;     // set when the file was downloaded and checked
    }

    // ------------------------------------------------------------------ what is being played, and what to check against

    /** Identifies the file being played (as far as the player says) and what its subtitles can be checked against. */
    private static final class SyncCtx {
        String key = "", type, imdb, filename, videoHash;
        int season = -1, episode = -1;
        long videoSize;
        LocalMatch local;
        final List<SubRef> hashRefs = Collections.synchronizedList(new ArrayList<SubRef>());
        boolean refDone;
        RefInfo ref;
    }

    private static final class LocalMatch {
        String itemId, msId, name;
        long size;
        double runtimeSec;
        JSONArray streams;
    }

    private static final class RefInfo {
        List<SubtitleSync.Cue> cues;
        String label;
    }

    /** The outcome of downloading and checking one subtitle. */
    private static final class Verdict {
        boolean drop, verified, trusted;
        int accuracy = -1;
        String status = "", detail = "", text;
    }

    private final Map<String, Verdict> verdicts = Collections.synchronizedMap(
            new LinkedHashMap<String, Verdict>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Verdict> e) {
                    return size() > 200;
                }
            });

    private final Map<String, String> rawTexts = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                    return size() > 80;
                }
            });

    private static String rawKey(SubRef r) { return r.kind + ":" + r.id + "|" + r.lang + "|" + r.season + "|" + r.episode; }

    private static String verdictKey(SubRef r, String mode) {
        return rawKey(r) + "|" + (r.sync == null ? "" : r.sync.key) + "|" + mode;
    }

    /** The subtitle exactly as the provider gives it (cached, so checking and serving download it once). */
    private String fetchRaw(Context c, SubRef r) throws Exception {
        String k = rawKey(r);
        String hit = rawTexts.get(k);
        if (hit != null) return hit;
        String text = fetchSubtitleText(c, r);
        if (text != null) rawTexts.put(k, text);
        return text;
    }

    /**
     * Jellyfin's own subtitle files, then every provider asked in parallel, in the configured languages. The best
     * candidates of each language are downloaded and checked while the list is built (script, then timing against
     * a reference that fits the video), and each entry's title says where it came from and how well it fits.
     */
    private JSONObject subtitles(Context c, String type, String id, String extraRaw, String self) throws Exception {
        JSONArray out = new JSONArray();
        if (!isSubtitlesEnabled(c)) return new JSONObject().put("subtitles", out);

        if (NO_LOCAL_SUBS.get() == null) {
            try {
                addLocalSubtitles(c, out, type, id, self);
            } catch (Throwable t) {
                Log.w(TAG, "local subtitles: " + t.getMessage());
            }
        }
        if (!STREMIO_ID.matcher(id).matches() || !("movie".equals(type) || "series".equals(type))) {
            return new JSONObject().put("subtitles", out);
        }

        final List<String> wanted = new ArrayList<>();
        List<String> forced = LANG_OVERRIDE.get();
        if (forced != null) {
            wanted.addAll(forced);
        } else {
            for (String l : getSubtitleLangs(c).split(",")) {
                String canon = canonLang(l);
                if (canon != null && !wanted.contains(canon)) wanted.add(canon);
            }
        }
        final Map<String, String> extras = parseExtra(dec(extraRaw));
        final String[] p = id.split(":");
        final boolean series = "series".equals(type) && p.length >= 3;
        final SyncCtx x = new SyncCtx();
        x.type = type; x.imdb = p[0];
        x.season = series ? parseInt(p[1]) : -1;
        x.episode = series ? parseInt(p[2]) : -1;
        x.filename = extras.get("filename");
        String vh = extras.get("videoHash");
        x.videoHash = vh != null && vh.matches("[0-9a-fA-F]{16}") ? vh.toLowerCase(Locale.ROOT) : null;
        try { x.videoSize = Long.parseLong(extras.getOrDefault("videoSize", "0")); } catch (Throwable ignored) {}
        x.key = Integer.toHexString((x.filename + "|" + x.videoHash + "|" + x.videoSize).hashCode());
        final String mode = getSubSync(c);

        // The file being played may be the library file: then its hash is known and so is its own timing.
        if (!mode.equals("off")) {
            x.local = localMatch(c, x);
            if (x.local != null && x.videoHash == null) x.videoHash = localHash(c, x.local);
        }

        final String key = getSubdlKey(c), wk = getWyzieKey(c), sk = getSubsourceKey(c), ok = getOscomKey(c);
        final String hash = x.videoHash;
        List<Callable<List<Sub>>> jobs = new ArrayList<>();
        if (isOsV3(c)) jobs.add(() -> addonSubs(OPENSUBS, type, id, extraRaw, 1, "os-", "OpenSubtitles", self));
        if (!key.isEmpty()) jobs.add(() -> subdlSubs(key, p[0], series, x.season, x.episode, wanted, self));
        if (!wk.isEmpty()) jobs.add(() -> wyzieSubs(wk, p[0], series, x.season, x.episode, wanted, self));
        if (!sk.isEmpty()) jobs.add(() -> subsourceSubs(sk, p[0], series, x.season, x.episode, wanted, self));
        if (!ok.isEmpty()) jobs.add(() -> oscomSubs(ok, p[0], series, x.season, x.episode, wanted, self, hash));
        int n = 0;
        for (String base : addonBases(getSubAddons(c))) {
            final String tag = "x" + n + "-";
            final String label = hostOf(base);
            n++;
            jobs.add(() -> addonSubs(base, type, id, extraRaw, 2, tag, label, self));
        }
        // Sources answer at their own pace. Take them as they arrive and answer shortly after the first useful
        // one instead of waiting for the slowest: a source still running is left to finish in the background (its
        // answer is cached, so the next request for this title already has it).
        final long t0 = System.currentTimeMillis();
        final long hardEnd = t0 + getSubBudget(c) * 1000L;          // never longer than the user's time limit
        final int[] st = new int[2];
        List<Sub> all = collectProgressive(jobs, fetchPool, SUBS_GRACE_MS, hardEnd, st);
        final int arrived = st[0], pending = st[1];
        final int stillRunning = pending;
        final long listedAfter = System.currentTimeMillis() - t0;

        final String hi = getSubHi(c);
        Set<String> seen = new HashSet<>();
        List<Sub> pool = new ArrayList<>();
        for (Sub sub : all) {
            if (sub.lang == null || sub.url == null || !seen.add(sub.url)) continue;
            if (hi.equals("exclude") && sub.hi) continue;
            if (sub.ref != null) sub.ref.sync = x;
            if (sub.trusted && sub.ref != null) x.hashRefs.add(sub.ref);
            sub.score = similarity(sub.name, x.filename);
            pool.add(sub);
        }
        // before checking: exact-file matches first, then the closest release names, hearing-impaired last if preferred
        final boolean preferHi = hi.equals("prefer");
        Collections.sort(pool, (u, w) -> {
            if (u.trusted != w.trusted) return u.trusted ? -1 : 1;
            if (u.score != w.score) return Integer.compare(w.score, u.score);
            if (preferHi && u.hi != w.hi) return u.hi ? -1 : 1;
            return Integer.compare(u.source, w.source);
        });

        List<String> groups = new ArrayList<>(wanted);
        if (groups.isEmpty()) for (Sub sub : pool) if (!groups.contains(sub.lang)) groups.add(sub.lang);
        int maxPerLang = getSubMax(c);

        // ---- download and check the best of each language, within a time limit
        int verifyN = getSubVerify(c);
        final boolean oscomOk = isVerifyOscom(c);
        List<Sub> toCheck = new ArrayList<>();
        if (verifyN > 0) {
            for (String g : groups) {
                // one from each provider in turn (each one's best first), so every source gets checked
                Map<String, List<Sub>> byProvider = new LinkedHashMap<>();
                for (Sub sub : pool) {
                    if (!g.equals(sub.lang) || sub.ref == null) continue;
                    if (sub.provider.equals("OpenSubtitles.com") && !sub.trusted && !oscomOk) continue;
                    List<Sub> q = byProvider.get(sub.provider);
                    if (q == null) { q = new ArrayList<>(); byProvider.put(sub.provider, q); }
                    q.add(sub);
                }
                int k = 0;
                for (int round = 0; k < verifyN; round++) {
                    boolean any = false;
                    for (List<Sub> q : byProvider.values()) {
                        if (round < q.size() && k < verifyN) { toCheck.add(q.get(round)); k++; any = true; }
                    }
                    if (!any) break;
                }
            }
        }
        List<Future<Verdict>> checks = new ArrayList<>();
        for (Sub sub : toCheck) checks.add(fetchPool.submit(() -> verify(c, x, sub, mode)));
        long vDeadline = Math.min(hardEnd, System.currentTimeMillis() + SUBS_CHECK_WAIT_MS);
        int done = 0;
        for (int i = 0; i < toCheck.size(); i++) {
            try {
                toCheck.get(i).verdict = checks.get(i).get(Math.max(1, vDeadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                done++;
            } catch (Throwable t) {
                // too slow: it is listed unchecked and keeps going, so the next request already has the answer
            }
        }
        // anything checked earlier (a previous request) counts even if it was not in this round
        for (Sub sub : pool) {
            if (sub.verdict == null && sub.ref != null) sub.verdict = verdicts.get(verdictKey(sub.ref, mode));
        }
        int minAcc = getSubMinAcc(c);
        List<Sub> kept = new ArrayList<>();
        for (Sub sub : pool) {
            Verdict v = sub.verdict;
            if (v != null && v.drop) continue;
            if (v != null && v.verified && !v.trusted && minAcc > 0 && v.accuracy >= 0 && v.accuracy < minAcc) continue;
            kept.add(sub);
        }
        // checked-and-fitting first, then unchecked, then checked-but-unconvincing; best accuracy first inside each
        Collections.sort(kept, (u, w) -> {
            int tu = tier(u), tw = tier(w);
            if (tu != tw) return Integer.compare(tu, tw);
            int au = accuracyOf(u, x.filename), aw = accuracyOf(w, x.filename);
            if (au != aw) return Integer.compare(aw, au);
            if (preferHi && u.hi != w.hi) return u.hi ? -1 : 1;
            return Integer.compare(u.source, w.source);
        });
        boolean titles = isSubTitles(c);
        for (String g : groups) {
            for (Sub sub : spread(kept, g, maxPerLang)) put(out, sub, titles, x.filename);
        }
        log(String.format(Locale.US, "subtitles %s  %d found (%d sources in %dms, %d still running), %d checked, answered in %dms%s%s", id, pool.size(),
                arrived, listedAfter, stillRunning, done, System.currentTimeMillis() - t0,
                x.local != null ? "  · library file recognised" : "", x.videoHash != null ? "  · hash " + x.videoHash.substring(0, 8) : ""));
        return new JSONObject().put("subtitles", out);
    }

    private static String hostOf(String base) {
        try { return new URL(base).getHost().replaceFirst("^www\\.", ""); } catch (Throwable t) { return "addon"; }
    }

    /** Candidates of one language in the given order, but no provider takes more than its share of the slots. */
    private static List<Sub> spread(List<Sub> ordered, String lang, int max) {
        List<Sub> ofLang = new ArrayList<>();
        Set<String> providers = new HashSet<>();
        for (Sub s : ordered) if (lang.equals(s.lang)) { ofLang.add(s); providers.add(s.provider); }
        int cap = Math.max(2, (int) Math.ceil(max / (double) Math.max(1, providers.size())) + 1);
        Map<String, Integer> used = new HashMap<>();
        List<Sub> out = new ArrayList<>(), skipped = new ArrayList<>();
        for (Sub s : ofLang) {
            if (out.size() >= max) break;
            int u = used.containsKey(s.provider) ? used.get(s.provider) : 0;
            if (u >= cap) { skipped.add(s); continue; }
            used.put(s.provider, u + 1);
            out.add(s);
        }
        for (Sub s : skipped) if (out.size() < max) out.add(s);
        return out;
    }

    /** 0 exact file / fitted, 1 not checked, 2 checked but not convincing. */
    private static int tier(Sub s) {
        Verdict v = s.verdict;
        if (v == null) return s.trusted ? 0 : 1;
        if (v.trusted) return 0;
        if (v.verified && (v.status.startsWith("✔"))) return 0;
        if (v.verified) return 2;
        return 1;
    }

    private static int accuracyOf(Sub s, String filename) {
        if (s.verdict != null && s.verdict.accuracy >= 0) return s.verdict.accuracy;
        int r = releasePct(s.name, filename);
        return r < 0 ? 0 : r / 2;   // a release-name guess counts for less than a measured fit
    }

    private static void put(JSONArray out, Sub s, boolean titles, String filename) {
        try {
            JSONObject o = new JSONObject().put("id", s.id).put("url", s.url).put("lang", s.lang);
            if (titles) {
                o.put("title", titleOf(s, filename));
                String f = (s.name == null || s.name.isEmpty() ? s.provider + "-" + s.lang : s.name).replaceAll("[^A-Za-z0-9._ \\-]", "_");
                o.put("file", f.endsWith(".srt") ? f : f + ".srt");
            }
            out.put(o);
        } catch (Throwable ignored) {}
    }

    /** Two lines, which players such as Nuvio show: how it fits, then where it comes from. */
    private static String titleOf(Sub s, String filename) {
        Verdict v = s.verdict;
        String line1;
        if (v != null && v.trusted) {
            line1 = "[✔ Exact file match (hash)]";
        } else if (v != null && !v.status.isEmpty()) {
            line1 = "[" + v.status + (v.accuracy >= 0 ? " | " + v.accuracy + "%" : "") + "]" + (v.detail.isEmpty() ? "" : " (" + v.detail + ")");
        } else {
            int r = releasePct(s.name, filename);
            line1 = r >= 0 ? "[≈ Release " + r + "% | not checked]" : "[Not checked]";
        }
        String name = s.name == null || s.name.isEmpty() ? "" : " " + s.name;
        return line1 + "\n[" + s.provider + (s.hi ? " · HI" : "") + "]" + name;
    }

    // ------------------------------------------------------------------ references, checking and sync

    private static String normName(String n) {
        if (n == null) return "";
        String t = n.replaceAll("(?i)\\s*\\[LAN\\]\\s*$", "").trim();
        int dot = t.lastIndexOf('.');
        if (dot > 0 && t.length() - dot <= 5) t = t.substring(0, dot);
        return t.toLowerCase(Locale.ROOT);
    }

    private static boolean sameFile(String played, String local) {
        String a = normName(played), b = normName(local);
        return !a.isEmpty() && (a.equals(b) || releasePct(a, b) >= 95);
    }

    /** The library file the player says it is playing, if the title is in Jellyfin; null when it cannot be told. */
    private LocalMatch localMatch(Context c, SyncCtx x) {
        if (x.filename == null && x.videoSize <= 0) return null;
        try {
            List<String> ids = itemsFor(c, x.season >= 0 ? "series" : "movie", x.imdb);
            if (ids == null) return null;
            for (String itemId : ids) {
                String target = itemId;
                if (x.season >= 0) {
                    target = findEpisode(c, itemId, x.season, x.episode);
                    if (target == null) continue;
                }
                JSONObject it = new JSONObject(jfGet(c, "/Users/" + userId(c) + "/Items/" + enc(target)));
                JSONArray srcs = it.optJSONArray("MediaSources");
                for (int i = 0; srcs != null && i < srcs.length(); i++) {
                    JSONObject ms = srcs.getJSONObject(i);
                    String path = ms.optString("Path", "");
                    String name = path.substring(path.lastIndexOf('/') + 1);
                    long size = ms.optLong("Size", 0);
                    if ((x.videoSize > 0 && size == x.videoSize) || (x.filename != null && sameFile(x.filename, name))) {
                        LocalMatch m = new LocalMatch();
                        m.itemId = target; m.msId = ms.optString("Id", target); m.name = name; m.size = size;
                        m.runtimeSec = it.optLong("RunTimeTicks", 0) / 1e7;
                        m.streams = ms.optJSONArray("MediaStreams");
                        return m;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "library match: " + t.getMessage());
        }
        return null;
    }

    /** The OpenSubtitles hash of the library file (its size plus its first and last 64 KB): two small range reads. */
    private String localHash(Context c, LocalMatch m) {
        if (m.size < 131072) return null;
        try {
            Map<String, String> h = new HashMap<>();
            jfAuth(h, jfToken(c));
            String url = JF + "/Videos/" + m.itemId + "/stream?static=true&MediaSourceId=" + enc(m.msId);
            int[] st = new int[1];
            h.put("Range", "bytes=0-65535");
            byte[] head = httpBytes("GET", url, h, null, 70000, st);
            if ((st[0] != 206 && st[0] != 200) || head.length != 65536) return null;
            h.put("Range", "bytes=" + (m.size - 65536) + "-" + (m.size - 1));
            byte[] tail = httpBytes("GET", url, h, null, 70000, st);
            if ((st[0] != 206 && st[0] != 200) || tail.length != 65536) return null;
            return osHash(m.size, head, tail);
        } catch (Throwable t) {
            Log.w(TAG, "library hash: " + t.getMessage());
            return null;
        }
    }

    static String osHash(long size, byte[] head, byte[] tail) {
        return String.format(Locale.US, "%016x", size + sumLe64(head) + sumLe64(tail));
    }

    private static long sumLe64(byte[] b) {
        long sum = 0;
        for (int i = 0; i + 8 <= b.length; i += 8) {
            long v = 0;
            for (int k = 7; k >= 0; k--) v = (v << 8) | (b[i + k] & 0xFF);
            sum += v;
        }
        return sum;
    }

    private static RefInfo refInfo(String text, String label, double runtimeSec) {
        if (text == null) return null;
        List<SubtitleSync.Cue> cues = SubtitleSync.parse(text);
        if (cues.size() < SubtitleSync.MIN_CUES) return null;
        long end = 0;
        for (SubtitleSync.Cue c : cues) end = Math.max(end, c.end);
        if (runtimeSec > 600 && end / 1000.0 < runtimeSec * 0.5) return null; // forced / signs-only tracks
        RefInfo r = new RefInfo();
        r.cues = cues; r.label = label;
        return r;
    }

    private static RefInfo refIfReady(SyncCtx x) {
        synchronized (x) { return x.refDone ? x.ref : null; }
    }

    /**
     * Something that is known to fit the video, in order of trust: a subtitle that matched the file's hash, a text
     * track of the library file itself. Null when there is none.
     */
    private RefInfo resolveRef(Context c, SyncCtx x) {
        synchronized (x) {
            if (x.refDone) return x.ref;
            RefInfo r = null;
            try {
                for (SubRef hr : new ArrayList<>(x.hashRefs)) {
                    if (r != null) break;
                    r = refInfo(fetchRaw(c, hr), "OpenSubtitles hash match", 0);
                }
                if (r == null && x.local != null) r = refFromLibrary(c, x.local);
            } catch (Throwable t) {
                Log.w(TAG, "reference: " + t.getMessage());
            }
            x.ref = r;
            x.refDone = true;
            log(r == null ? "sync reference: none for this file" : "sync reference: " + r.label + " (" + r.cues.size() + " lines)");
            return r;
        }
    }

    private RefInfo refFromLibrary(Context c, LocalMatch m) throws Exception {
        if (m.streams == null) return null;
        List<JSONObject> tracks = new ArrayList<>();
        for (int i = 0; i < m.streams.length(); i++) {
            JSONObject st = m.streams.optJSONObject(i);
            if (st == null || !"Subtitle".equals(st.optString("Type")) || st.optBoolean("IsForced") || !st.optBoolean("IsTextSubtitleStream", true)) continue;
            tracks.add(st);
        }
        Collections.sort(tracks, (a, b) -> {
            boolean ea = "eng".equals(canonLang(a.optString("Language", ""))), eb = "eng".equals(canonLang(b.optString("Language", "")));
            return ea == eb ? 0 : ea ? -1 : 1;
        });
        for (int i = 0; i < tracks.size() && i < 3; i++) {
            JSONObject st = tracks.get(i);
            SubRef r = new SubRef();
            r.kind = "jf";
            r.id = "/Videos/" + m.itemId + "/" + m.msId + "/Subtitles/" + st.optInt("Index") + "/0/Stream.srt";
            String lang = canonLang(st.optString("Language", ""));
            r.lang = lang == null ? "und" : lang;
            try {
                RefInfo ri = refInfo(fetchSubtitleText(c, r), "Jellyfin file (" + r.lang + " track)", m.runtimeSec);
                if (ri != null) return ri;
            } catch (Throwable t) {
                Log.w(TAG, "library track: " + t.getMessage());
            }
        }
        return null;
    }

    /** Downloads a candidate and checks it: really the right script, then its timing against the reference. */
    private Verdict verify(Context c, SyncCtx x, Sub s, String mode) {
        SubRef r = s.ref;
        String vk = verdictKey(r, mode);
        Verdict cached = verdicts.get(vk);
        if (cached != null) return cached;
        Verdict v = new Verdict();
        String text;
        try {
            text = fetchRaw(c, r);
        } catch (QuotaException q) {
            v.status = "≈ Not checked (daily download limit reached)";
            return v;
        } catch (Throwable t) {
            v.status = "≈ Could not download to check";
            log("subtitle " + s.provider + " " + r.lang + " could not be downloaded: " + t.getMessage());
            return v;
        }
        if (text == null) { v.drop = true; log("subtitle " + s.provider + " " + r.lang + " has no matching file"); verdicts.put(vk, v); return v; }
        String problem = scriptProblem(r.lang, text);
        if (problem != null) {
            v.drop = true; v.status = problem;
            log("subtitle dropped (" + s.provider + " " + r.lang + "): " + problem);
            verdicts.put(vk, v);
            return v;
        }
        if (SubtitleSync.parse(text).size() < 15) { v.drop = true; v.status = "too few lines"; verdicts.put(vk, v); return v; }
        v.text = text;
        if (s.trusted) {
            v.trusted = true; v.verified = true; v.accuracy = 100; v.status = "✔ Exact file match (hash)";
        } else if (mode.equals("off")) {
            v.status = "≈ Sync check is off";
            v.accuracy = Math.max(-1, releasePct(s.name, x.filename));
        } else {
            RefInfo ref = resolveRef(c, x);
            if (ref == null) {
                v.status = "≈ Not verified (nothing to compare with)";
                v.accuracy = Math.max(-1, releasePct(s.name, x.filename));
            } else {
                SubtitleSync.Result res = SubtitleSync.align(ref.cues, SubtitleSync.parse(text));
                log(String.format(Locale.US, "sync %s %s: %s  [vs %s]", s.provider, r.lang, res.note, ref.label));
                String n = res.note;
                v.accuracy = res.scoreAfter > 0 || res.scoreBefore > 0 ? (int) Math.round(Math.max(res.scoreAfter, res.scoreBefore) * 100) : -1;
                v.verified = true;
                if (res.applied) {
                    boolean parts = n.startsWith("applied in two parts");
                    v.detail = parts ? "fixed in two parts" : String.format(Locale.US, "%+.2fs%s", res.offsetSec,
                            Math.abs(res.ratio - 1) > 0.0004 ? String.format(Locale.US, " ×%.4f", res.ratio) : "");
                    if (mode.equals("check")) {
                        v.status = "≈ Out of sync with " + ref.label + ", not changed";
                    } else {
                        v.status = "✔ Synced to " + ref.label;
                        v.text = SubtitleSync.write(res.cues);
                    }
                } else if (n.startsWith("already in sync") || n.startsWith("no measurable gain")) {
                    v.status = "✔ In sync with " + ref.label;
                } else if (n.startsWith("timing differs")) {
                    v.status = "⚠ Different cut from " + ref.label + ", left as is";
                } else if (n.startsWith("covers a different part")) {
                    v.status = "⚠ Partial subtitle"; v.accuracy = -1;
                } else if (n.startsWith("too few cues")) {
                    v.status = "≈ Too few lines to check"; v.verified = false; v.accuracy = -1;
                } else {
                    v.status = "⚠ Does not match " + ref.label;
                }
            }
        }
        verdicts.put(vk, v);
        return v;
    }

    /** Percent of shared words between a subtitle's release name and the playing file, plus a bonus for the same group. */
    static int releasePct(String release, String filename) {
        if (release == null || filename == null || release.isEmpty() || filename.isEmpty()) return -1;
        String[] a = release.toLowerCase(Locale.ROOT).split("[^a-z0-9]+"), b = filename.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        Set<String> sa = new HashSet<>(), sb = new HashSet<>();
        for (String t : a) if (t.length() >= 2 && !t.equals("srt") && !t.equals("mkv") && !t.equals("mp4")) sa.add(t);
        for (String t : b) if (t.length() >= 2 && !t.equals("srt") && !t.equals("mkv") && !t.equals("mp4")) sb.add(t);
        if (sa.isEmpty() || sb.isEmpty()) return -1;
        int inter = 0;
        for (String t : sa) if (sb.contains(t)) inter++;
        int pct = (int) Math.round(100.0 * inter / (sa.size() + sb.size() - inter));
        String ga = lastToken(a), gb = lastToken(b);
        if (!ga.isEmpty() && ga.equals(gb) && ga.length() >= 3) pct = Math.min(100, pct + 15);
        return pct;
    }

    /** null when the text is in the language it claims (or too short to tell); otherwise why it was dropped. */
    static String scriptProblem(String lang, String text) {
        String expect = scriptOf(lang);
        if (expect == null || text == null) return null;
        int[] counts = new int[8]; // latin, arabic, hebrew, cyrillic, greek, cjk, thai, indic
        int letters = 0, seen = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.contains("-->") || t.matches("\\d+")) continue;
            t = t.replaceAll("<[^>]*>|\\{[^}]*\\}", "");
            for (int i = 0; i < t.length() && seen < 80000; i++, seen++) {
                int cp = t.charAt(i);
                if (!Character.isLetter(cp)) continue;
                letters++;
                if (cp >= 0x0600 && cp <= 0x06FF || cp >= 0x0750 && cp <= 0x077F || cp >= 0xFB50 && cp <= 0xFDFF || cp >= 0xFE70 && cp <= 0xFEFF) counts[1]++;
                else if (cp >= 0x0590 && cp <= 0x05FF) counts[2]++;
                else if (cp >= 0x0400 && cp <= 0x04FF) counts[3]++;
                else if (cp >= 0x0370 && cp <= 0x03FF) counts[4]++;
                else if (cp >= 0x4E00 && cp <= 0x9FFF || cp >= 0x3040 && cp <= 0x30FF || cp >= 0xAC00 && cp <= 0xD7AF) counts[5]++;
                else if (cp >= 0x0E00 && cp <= 0x0E7F) counts[6]++;
                else if (cp >= 0x0900 && cp <= 0x09FF) counts[7]++;
                else if (cp < 0x250) counts[0]++;
            }
        }
        if (letters < 120) return null;
        int idx = "latin arabic hebrew cyrillic greek cjk thai indic".indexOf(expect);
        int which = idx < 0 ? 0 : java.util.Arrays.asList("latin", "arabic", "hebrew", "cyrillic", "greek", "cjk", "thai", "indic").indexOf(expect);
        if (counts[which] < letters * 0.5) return "✖ Not really " + expect + " text";
        return null;
    }

    private static String scriptOf(String lang) {
        if (lang == null) return null;
        switch (lang) {
            case "ara": case "per": case "urd": case "kur": return "arabic";
            case "heb": return "hebrew";
            case "rus": case "ukr": case "bul": return "cyrillic";
            case "ell": return "greek";
            case "chi": case "jpn": case "kor": return "cjk";
            case "tha": return "thai";
            case "hin": case "ben": return "indic";
            case "eng": case "fre": case "spa": case "ger": case "ita": case "por": case "pob": case "tur": case "pol": case "dut":
            case "swe": case "dan": case "nor": case "fin": case "hun": case "cze": case "rum": case "hrv": case "vie": case "ind":
                return "latin";
            default: return null;
        }
    }

    /** How many words the release name shares with the playing file, plus a bonus for the same release group. */
    static int similarity(String release, String filename) {
        if (release == null || filename == null || release.isEmpty() || filename.isEmpty()) return 0;
        String[] a = release.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        String[] b = filename.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        Set<String> inFile = new HashSet<>();
        for (String t : b) if (t.length() >= 2) inFile.add(t);
        int score = 0;
        Set<String> counted = new HashSet<>();
        for (String t : a) if (t.length() >= 2 && inFile.contains(t) && counted.add(t)) score++;
        String lastA = lastToken(a), lastB = lastToken(b);
        if (!lastA.isEmpty() && lastA.equals(lastB) && lastA.length() >= 3) score += 3;
        return score;
    }

    private static String lastToken(String[] t) {
        for (int i = t.length - 1; i >= 0; i--) {
            if (t[i].length() >= 2 && !t[i].equals("srt") && !t[i].equals("mkv") && !t[i].equals("mp4")) return t[i];
        }
        return "";
    }

    /** Any Stremio subtitle addon (OpenSubtitles V3 is one): its /subtitles answer, served through the bridge. */
    private List<Sub> addonSubs(String base, String type, String id, String extraRaw, int source, String tag, String provider, String self) {
        List<Sub> out = new ArrayList<>();
        String url = base + "/subtitles/" + type + "/" + id + (extraRaw.isEmpty() ? "" : "/" + extraRaw) + ".json";
        JSONObject d = fetchJson(url, 20000, SUBS_TTL_MS);
        JSONArray arr = d == null ? null : d.optJSONArray("subtitles");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            String lang = canonLang(o.optString("lang", ""));
            if (!u.startsWith("https://") || lang == null) continue;
            SubRef r = new SubRef();
            r.kind = "url"; r.id = u; r.lang = lang;
            r.season = seasonOf(id); r.episode = episodeOf(id);
            String name = o.optString("subtitleFileName", o.optString("movieReleaseName", o.optString("title", "")));
            out.add(meta(makeSub(tag + o.optString("id", String.valueOf(i)), subLink(self, r), lang, name, source), provider, false, false, r));
        }
        return out;
    }

    private static int seasonOf(String id) { String[] p = id.split(":"); return p.length >= 3 ? parseInt(p[1]) : -1; }
    private static int episodeOf(String id) { String[] p = id.split(":"); return p.length >= 3 ? parseInt(p[2]) : -1; }

    private static final Pattern SUBDL_PATH = Pattern.compile("^/subtitle/(\\d{1,12}-\\d{1,12})\\.zip$");
    private static final String PROVIDER_UA = "Jellyarr v3.0";

    /** What a subtitle link served by the bridge stands for; the provider is asked only when the file is opened. */
    private static final class SubRef {
        String kind;   // subdl, subsource, wyzie, oscom
        String id;     // provider id (Wyzie: its download address)
        String lang;
        int season = -1, episode = -1;
        SyncCtx sync;
    }

    private final Map<String, SubRef> subRefs = Collections.synchronizedMap(
            new LinkedHashMap<String, SubRef>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SubRef> e) {
                    return size() > 600;
                }
            });

    private String subLink(String self, SubRef ref) {
        if (WARM.get() != null) return "";
        String t = randomHex(8);
        subRefs.put(t, ref);
        return self + "/sub/t/" + t + ".srt";
    }

    private static Sub meta(Sub s, String provider, boolean hi, boolean trusted, SubRef r) {
        s.provider = provider; s.hi = hi; s.trusted = trusted; s.ref = r;
        return s;
    }

    private static Sub makeSub(String id, String url, String lang, String name, int source) {
        Sub s = new Sub();
        s.id = id; s.url = url; s.lang = lang; s.name = name; s.source = source;
        return s;
    }

    private static List<String> codes(List<String> wanted, int column, boolean lower) {
        List<String> out = new ArrayList<>();
        for (String w : wanted) {
            for (String[] row : LANGS) {
                if (row[0].equals(w)) {
                    String v = row[column];
                    if (w.equals("pob") && column == 2) v = "pt-br";
                    if (!v.isEmpty()) out.add(lower ? v.toLowerCase(Locale.ROOT) : v);
                }
            }
        }
        return out;
    }

    /** SubDL: searched with the user's own key. Its result urls carry that key; only the zip's id is kept. */
    private List<Sub> subdlSubs(String key, String imdb, boolean series, int season, int episode, List<String> wanted, String self) {
        List<Sub> out = new ArrayList<>();
        List<String> cs = codes(wanted, 3, false);
        if (!wanted.isEmpty() && cs.isEmpty()) return out;
        StringBuilder q = new StringBuilder(subdlApi).append("?api_key=").append(enc(key))
                .append("&imdb_id=").append(imdb).append("&subs_per_page=30&client=jellyarr");
        if (!cs.isEmpty()) q.append("&languages=").append(String.join(",", cs));
        if (series) q.append("&type=tv&season_number=").append(season).append("&episode_number=").append(episode);
        else q.append("&type=movie");
        JSONObject d = fetchJson(q.toString(), 20000, SUBS_TTL_MS);
        JSONArray arr = d == null || !d.optBoolean("status", false) ? null : d.optJSONArray("subtitles");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String path = o.optString("url", "");
            int qm = path.indexOf('?');
            if (qm >= 0) path = path.substring(0, qm);
            Matcher m = SUBDL_PATH.matcher(path);
            String lang = canonLang(o.optString("language", o.optString("lang", "")));
            if (!m.matches() || lang == null) continue;
            SubRef r = new SubRef();
            r.kind = "subdl"; r.id = m.group(1); r.lang = lang;
            if (series) { r.season = season; r.episode = episode; }
            out.add(meta(makeSub("subdl-" + m.group(1), subLink(self, r), lang, o.optString("release_name", o.optString("name", "")), 0), "SubDL", o.optBoolean("hi"), false, r));
        }
        return out;
    }

    /** Wyzie: results are direct UTF-8 .srt addresses; they are served through the bridge to keep its tokens private. */
    private List<Sub> wyzieSubs(String key, String imdb, boolean series, int season, int episode, List<String> wanted, String self) {
        List<Sub> out = new ArrayList<>();
        List<String> cs = codes(wanted, 2, true);
        if (!wanted.isEmpty() && cs.isEmpty()) return out;
        StringBuilder q = new StringBuilder(wyzieApi).append("/search?id=").append(imdb).append("&format=srt");
        if (series) q.append("&season=").append(season).append("&episode=").append(episode);
        if (!cs.isEmpty()) q.append("&language=").append(String.join(",", cs));
        q.append("&key=").append(enc(key));
        String body = fetchText(q.toString(), null, 20000, SUBS_TTL_MS);
        if (body == null) return out;
        try {
            JSONArray arr = new JSONArray(body);
            for (int i = 0; i < arr.length() && out.size() < 40; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || o.optBoolean("machine") || o.optBoolean("ai")) continue;
                String url = o.optString("url", "");
                String lang = canonLang(o.optString("language", ""));
                if (!url.startsWith("https://") || lang == null) continue;
                SubRef r = new SubRef();
                r.kind = "wyzie"; r.id = url; r.lang = lang;
                out.add(meta(makeSub("wyzie-" + o.optString("id", String.valueOf(i)), subLink(self, r), lang,
                        o.optString("release", o.optString("fileName", "")), 0), "Wyzie", o.optBoolean("isHearingImpaired"), false, r));
            }
        } catch (Throwable t) {
            Log.w(TAG, "wyzie: " + t.getMessage());
        }
        return out;
    }

    /** SubSource: the title (and season) is found by IMDb id, then its subtitles are listed per language. */
    private List<Sub> subsourceSubs(String key, String imdb, boolean series, int season, int episode, List<String> wanted, String self) {
        List<Sub> out = new ArrayList<>();
        Map<String, String> h = new HashMap<>();
        h.put("X-API-Key", key);
        try {
            String mv = fetchText(subsourceApi + "/movies/search?searchType=imdb&imdb=" + imdb + (series ? "&season=" + season : ""), h, 15000, META_TTL_MS);
            if (mv == null) return out;
            JSONArray data = new JSONObject(mv).optJSONArray("data");
            long movieId = -1;
            for (int i = 0; data != null && i < data.length() && movieId < 0; i++) {
                JSONObject o = data.optJSONObject(i);
                if (o != null && (!series || o.isNull("season") || o.optInt("season", season) == season)) movieId = o.optLong("movieId", -1);
            }
            if (movieId < 0) return out;
            List<String> names = codes(wanted, 4, true);
            if (names.isEmpty()) names.add("");
            for (String lang : names) {
                String body = fetchText(subsourceApi + "/subtitles?movieId=" + movieId + (lang.isEmpty() ? "" : "&language=" + enc(lang)) + "&limit=30", h, 15000, SUBS_TTL_MS);
                JSONArray arr = body == null ? null : new JSONObject(body).optJSONArray("data");
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    String l = o == null ? null : canonLang(o.optString("language", lang));
                    if (o == null || l == null || o.optBoolean("foreignParts")) continue;
                    JSONArray ri = o.optJSONArray("releaseInfo");
                    StringBuilder rel = new StringBuilder();
                    for (int k = 0; ri != null && k < ri.length() && k < 4; k++) rel.append(ri.optString(k)).append(' ');
                    SubRef r = new SubRef();
                    r.kind = "subsource"; r.id = String.valueOf(o.optLong("subtitleId")); r.lang = l;
                    if (series) { r.season = season; r.episode = episode; }
                    out.add(meta(makeSub("subsource-" + r.id, subLink(self, r), l, rel.toString().trim(), 0), "SubSource", o.optBoolean("hearingImpaired"), false, r));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "subsource: " + t.getMessage());
        }
        return out;
    }

    /** OpenSubtitles.com: its API wants the query parameters in alphabetical order, or it redirects. */
    private List<Sub> oscomSubs(String key, String imdb, boolean series, int season, int episode, List<String> wanted, String self, String hash) {
        List<Sub> out = new ArrayList<>();
        Map<String, String> h = new HashMap<>();
        h.put("Api-Key", key);
        h.put("User-Agent", PROVIDER_UA);
        java.util.TreeMap<String, String> q = new java.util.TreeMap<>();
        String digits = imdb.replaceFirst("^tt", "");
        if (series) {
            q.put("parent_imdb_id", digits); q.put("season_number", String.valueOf(season));
            q.put("episode_number", String.valueOf(episode)); q.put("type", "episode");
        } else {
            q.put("imdb_id", digits); q.put("type", "movie");
        }
        List<String> cs = codes(wanted, 2, false);
        if (!cs.isEmpty()) q.put("languages", String.join(",", cs).toLowerCase(Locale.ROOT));
        if (hash != null) q.put("moviehash", hash);
        StringBuilder url = new StringBuilder(oscomApi).append("/subtitles?");
        for (Map.Entry<String, String> e : q.entrySet()) url.append(e.getKey()).append('=').append(enc(e.getValue()).replace("%2C", ",")).append('&');
        url.setLength(url.length() - 1);
        String body = fetchText(url.toString(), h, 20000, SUBS_TTL_MS);
        if (body == null) return out;
        try {
            JSONArray arr = new JSONObject(body).optJSONArray("data");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject at = arr.getJSONObject(i).optJSONObject("attributes");
                if (at == null || at.optBoolean("machine_translated") || at.optBoolean("ai_translated") || at.optBoolean("foreign_parts_only")) continue;
                JSONArray files = at.optJSONArray("files");
                String lang = canonLang(at.optString("language", ""));
                if (files == null || files.length() == 0 || lang == null) continue;
                SubRef r = new SubRef();
                r.kind = "oscom"; r.id = String.valueOf(files.getJSONObject(0).optLong("file_id")); r.lang = lang;
                out.add(meta(makeSub("oscom-" + r.id, subLink(self, r), lang, at.optString("release", ""), 0), "OpenSubtitles.com",
                        at.optBoolean("hearing_impaired"), at.optBoolean("moviehash_match"), r));
            }
        } catch (Throwable t) {
            Log.w(TAG, "opensubtitles.com: " + t.getMessage());
        }
        return out;
    }

    private final Map<String, byte[]> srtCache = Collections.synchronizedMap(
            new LinkedHashMap<String, byte[]>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> e) {
                    return size() > 80;
                }
            });

    private static final Pattern SUB_TOKEN = Pattern.compile("^([0-9a-f]{16})\\.srt$");

    /** Opens a subtitle link: the checked (and synced) text when it exists, else the download, synced if possible. */
    private Resp subFile(Context c, String name) {
        Matcher m = SUB_TOKEN.matcher(name);
        if (!m.matches()) return Resp.text(404, "Not found");
        SubRef ref = subRefs.get(m.group(1));
        if (ref == null) return Resp.text(404, "This subtitle link expired. Open the title again.");
        String mode = getSubSync(c);
        String vk = verdictKey(ref, mode);
        byte[] body = srtCache.get(vk);
        if (body == null) {
            Verdict v = verdicts.get(vk);
            long t0 = System.currentTimeMillis();
            try {
                String text = v != null && v.text != null ? v.text : fetchRaw(c, ref);
                if (text == null) return Resp.text(404, "No matching subtitle file in this download.");
                if (v == null && ref.sync != null && mode.equals("auto")) {
                    RefInfo ri = refIfReady(ref.sync);   // never waits here: the check normally ran while the list was built
                    if (ri != null) {
                        SubtitleSync.Result res = SubtitleSync.align(ri.cues, SubtitleSync.parse(text));
                        log(String.format(Locale.US, "sync %s %s: %s  [vs %s]", ref.kind, ref.lang, res.note, ri.label));
                        if (res.applied) text = SubtitleSync.write(res.cues);
                    }
                }
                body = text.getBytes(StandardCharsets.UTF_8);
                srtCache.put(vk, body);
                log(String.format(Locale.US, "subtitle %s %s  %s  (%.1fs)", ref.kind, ref.lang, human(body.length), (System.currentTimeMillis() - t0) / 1000.0));
            } catch (QuotaException q) {
                log("subtitle " + ref.kind + ": " + q.getMessage());
                return Resp.text(429, q.getMessage());
            } catch (Throwable t) {
                Log.w(TAG, "subtitle " + ref.kind + ": " + t.getMessage());
                log("subtitle " + ref.kind + " failed: " + t.getMessage());
                return Resp.text(502, "Could not download the subtitle.");
            }
        }
        Resp r = new Resp();
        r.type = "application/x-subrip; charset=utf-8";
        r.body = body;
        r.maxAge = 3600;
        return r;
    }

    private static final class QuotaException extends Exception {
        QuotaException(String m) { super(m); }
    }

    private String fetchSubtitleText(Context c, SubRef ref) throws Exception {
        int[] st = new int[1];
        switch (ref.kind) {
            case "subdl": {
                byte[] zip = httpBytes("GET", subdlDl + "/subtitle/" + ref.id + ".zip", null, null, 6 * 1024 * 1024, st);
                if (st[0] != 200) throw new Exception("SubDL HTTP " + st[0]);
                return pickSrt(zip, ref.lang, ref.season, ref.episode);
            }
            case "subsource": {
                Map<String, String> h = new HashMap<>();
                h.put("X-API-Key", getSubsourceKey(c));
                byte[] zip = httpBytes("GET", subsourceApi + "/subtitles/" + ref.id + "/download", h, null, 10 * 1024 * 1024, st);
                if (st[0] != 200) throw new Exception("SubSource HTTP " + st[0]);
                return pickSrt(zip, ref.lang, ref.season, ref.episode);
            }
            case "wyzie": {
                URL u = new URL(ref.id);
                if (!u.getHost().equals(new URL(wyzieApi).getHost())) throw new Exception("unexpected Wyzie host");
                byte[] b = httpBytes("GET", ref.id, null, null, 3 * 1024 * 1024, st);
                if (st[0] != 200) throw new Exception("Wyzie HTTP " + st[0]);
                return decodeSubtitle(b, ref.lang);
            }
            case "oscom": {
                Map<String, String> h = new HashMap<>();
                h.put("Api-Key", getOscomKey(c));
                h.put("User-Agent", PROVIDER_UA);
                h.put("Content-Type", "application/json");
                h.put("Accept", "application/json");
                byte[] resp = httpBytes("POST", oscomApi + "/download", h, ("{\"file_id\":" + Long.parseLong(ref.id) + "}").getBytes(StandardCharsets.UTF_8), 64 * 1024, st);
                if (st[0] == 406 || st[0] == 429) throw new QuotaException("OpenSubtitles daily download limit reached.");
                if (st[0] != 200) throw new Exception("OpenSubtitles HTTP " + st[0]);
                JSONObject j = new JSONObject(new String(resp, StandardCharsets.UTF_8));
                String link = j.optString("link", "");
                URL lu = new URL(link);
                if (!lu.getProtocol().equals("https") || !lu.getHost().endsWith("opensubtitles.com")) throw new Exception("unexpected download host");
                byte[] b = httpBytes("GET", link, null, null, 3 * 1024 * 1024, st);
                if (st[0] != 200) throw new Exception("OpenSubtitles file HTTP " + st[0]);
                return decodeSubtitle(b, ref.lang);
            }
            case "url": {
                URL u = new URL(ref.id);
                if (!publicHttps(u)) throw new Exception("blocked address");
                byte[] b = httpBytes("GET", ref.id, null, null, 6 * 1024 * 1024, st);
                if (st[0] != 200) throw new Exception("HTTP " + st[0]);
                if (b.length > 4 && b[0] == 'P' && b[1] == 'K') return pickSrt(b, ref.lang, ref.season, ref.episode);
                return decodeSubtitle(b, ref.lang);
            }
            case "jf": { // a subtitle track of the library file (the reference), kept only for the sync check
                Map<String, String> h = new HashMap<>();
                jfAuth(h, jfToken(c));
                byte[] b = httpBytes("GET", JF + ref.id, h, null, 6 * 1024 * 1024, st);
                if (st[0] != 200) throw new Exception("Jellyfin HTTP " + st[0]);
                return decodeSubtitle(b, ref.lang);
            }
            default:
                return null;
        }
    }

    /** Only https addresses that are not on this device or its networks: the address came from a third party. */
    private static boolean publicHttps(URL u) {
        try {
            if (!u.getProtocol().equals("https") || u.getHost().equalsIgnoreCase("localhost")) return false;
            for (java.net.InetAddress a : java.net.InetAddress.getAllByName(u.getHost())) {
                if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()) return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** One HTTP call returning the body (up to {@code max} bytes); the status goes to {@code status[0]}. */
    private static byte[] httpBytes(String method, String url, Map<String, String> headers, byte[] body, int max, int[] status) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", PROVIDER_UA);
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            if (body != null) {
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) { os.write(body); }
            }
            status[0] = conn.getResponseCode();
            InputStream in = status[0] >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return in == null ? new byte[0] : readAll(in, max);
        } finally {
            conn.disconnect();
        }
    }

    /** GET returning the body as text (redirects followed), cached; null when unreachable. */
    private String fetchText(String url, Map<String, String> headers, int readTimeoutMs, long ttlMs) {
        long now = System.currentTimeMillis();
        CachedJson hit = jsonCache.get("text|" + url);
        if (hit != null && now - hit.at < ttlMs) return hit.json.optString("t", null);
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", PROVIDER_UA);
            conn.setRequestProperty("Accept", "application/json");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            int code = conn.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "HTTP " + code + " for " + redact(url));
                conn.disconnect();
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                String body = new String(readAll(in, 8 * 1024 * 1024), StandardCharsets.UTF_8);
                jsonCache.put("text|" + url, new CachedJson(now, new JSONObject().put("t", body)));
                return body;
            } finally {
                conn.disconnect();
            }
        } catch (Throwable t) {
            Log.w(TAG, "fetch " + redact(url) + ": " + t.getMessage());
            return null;
        }
    }

    /** The subtitle text inside a zip: the episode's file for a series, the main one for a movie; null when unsure. */
    static String pickSrt(byte[] zip, String lang, int season, int episode) throws Exception {
        List<String> names = new ArrayList<>();
        List<byte[]> data = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null && names.size() < 400) {
                if (e.isDirectory() || !e.getName().toLowerCase(Locale.ROOT).endsWith(".srt")) continue;
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = zin.read(buf)) != -1) {
                    b.write(buf, 0, n);
                    if (b.size() > 3 * 1024 * 1024) break;
                }
                names.add(e.getName());
                data.add(b.toByteArray());
            }
        }
        if (names.isEmpty()) return null;
        int pick = -1;
        if (season >= 0 && episode >= 0) {
            for (int i = 0; i < names.size(); i++) {
                if (fileMatchesEpisode(names.get(i), season, episode) && (pick < 0 || data.get(i).length > data.get(pick).length)) pick = i;
            }
            if (pick < 0 && names.size() == 1) pick = 0; // single file: the search already asked for this episode
        } else {
            for (int i = 0; i < names.size(); i++) {
                String low = names.get(i).toLowerCase(Locale.ROOT);
                if (low.contains("commentary") || low.contains("forced")) continue;
                if (pick < 0 || data.get(i).length > data.get(pick).length) pick = i;
            }
            if (pick < 0) pick = 0;
        }
        return pick < 0 ? null : decodeSubtitle(data.get(pick), lang);
    }

    /** UTF-8 when the bytes are valid UTF-8, otherwise the legacy character set of the language. */
    static String decodeSubtitle(byte[] b, String lang) {
        int off = (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(b, off, b.length - off)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            try {
                return new String(b, off, b.length - off, java.nio.charset.Charset.forName(legacyCharset(lang)));
            } catch (Throwable t) {
                return new String(b, off, b.length - off, StandardCharsets.ISO_8859_1);
            }
        }
    }

    private void addLocalSubtitles(Context c, JSONArray out, String type, String id, String self) throws Exception {
        List<String> itemIds = new ArrayList<>();
        if (id.startsWith("jellyarr:")) {
            itemIds.add(id.substring("jellyarr:".length()));
        } else {
            String[] p = id.split(":");
            int season = p.length >= 3 ? parseInt(p[1]) : -1;
            int episode = p.length >= 3 ? parseInt(p[2]) : -1;
            List<String> ids = itemsFor(c, type, p[0]);
            if (ids == null) return;
            for (String itemId : ids) {
                if ("series".equals(type) && season >= 0) {
                    String ep = findEpisode(c, itemId, season, episode);
                    if (ep != null) itemIds.add(ep);
                } else if (!"series".equals(type)) {
                    itemIds.add(itemId);
                }
            }
        }
        for (String itemId : itemIds) {
            JSONObject it = new JSONObject(jfGet(c, "/Users/" + userId(c) + "/Items/" + enc(itemId)));
            JSONArray sources = it.optJSONArray("MediaSources");
            if (sources == null) continue;
            for (int i = 0; i < sources.length(); i++) {
                JSONObject ms = sources.getJSONObject(i);
                collectExternalSubs(ms, itemId, ms.optString("Id", itemId), self, out);
            }
        }
    }

    /** External (sidecar) subtitle streams of a Jellyfin media source, as Stremio subtitle objects. */
    private static void collectExternalSubs(JSONObject ms, String itemId, String msId, String self,
                                            JSONArray subs) throws Exception {
        JSONArray streamsArr = ms.optJSONArray("MediaStreams");
        if (streamsArr == null) return;
        for (int k = 0; k < streamsArr.length(); k++) {
            JSONObject st = streamsArr.getJSONObject(k);
            if (!"Subtitle".equals(st.optString("Type")) || !st.optBoolean("IsExternal")
                    || !st.optBoolean("SupportsExternalStream", true)) continue;
            int idx = st.optInt("Index");
            String codec = st.optString("Codec", "srt").toLowerCase(Locale.ROOT);
            String fmt = codec.contains("ass") || codec.contains("ssa") ? "ass" : codec.contains("vtt") ? "vtt" : "srt";
            subs.put(new JSONObject()
                    .put("id", "jellyfin-" + msId + "-" + idx)
                    .put("url", self + "/jf/sub/" + itemId + "/" + enc(msId) + "/" + idx + "." + fmt)
                    .put("lang", st.optString("Language", "und")));
        }
    }

    private String findEpisode(Context c, String seriesId, int season, int episode) throws Exception {
        JSONObject eps = new JSONObject(jfGet(c, "/Shows/" + enc(seriesId) + "/Episodes?userId=" + userId(c) + "&season=" + season));
        JSONArray arr = eps.optJSONArray("Items");
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.getJSONObject(i);
            int s = e.optInt("ParentIndexNumber", -1);
            int n = e.optInt("IndexNumber", -1);
            int end = e.optInt("IndexNumberEnd", n);
            if (s == season && episode >= n && episode <= end) return e.optString("Id");
        }
        return null;
    }

    private void safeAddLocal(Context c, JSONArray out, String itemId, String self) {
        try {
            addLocal(c, out, itemId, self);
        } catch (Throwable t) {
            Log.w(TAG, "local item " + itemId + ": " + t.getMessage());
        }
    }

    private void addLocal(Context c, JSONArray out, String itemId, String self) throws Exception {
        JSONObject it = new JSONObject(jfGet(c, "/Users/" + userId(c) + "/Items/" + enc(itemId)));
        JSONArray sources = it.optJSONArray("MediaSources");
        if (sources == null) return;
        for (int i = 0; i < sources.length(); i++) {
            JSONObject ms = sources.getJSONObject(i);
            String msId = ms.optString("Id", itemId);
            String path = ms.optString("Path", "");
            String file = path.isEmpty() ? it.optString("Name") : path.substring(path.lastIndexOf('/') + 1);
            long size = ms.optLong("Size", 0);
            String res = "";
            JSONArray subs = new JSONArray();
            JSONArray streamsArr = ms.optJSONArray("MediaStreams");
            if (streamsArr != null) {
                for (int k = 0; k < streamsArr.length(); k++) {
                    JSONObject st = streamsArr.getJSONObject(k);
                    String t = st.optString("Type");
                    if ("Video".equals(t) && res.isEmpty()) res = resolutionLabel(st.optInt("Width", 0), st.optInt("Height", 0));
                }
            }
            JSONArray vsubs = new JSONArray();
            collectExternalSubs(ms, itemId, msId, self, vsubs);
            JSONObject s = new JSONObject();
            s.put("name", "Jellyarr\n📁 " + (res.isEmpty() ? "Local" : res));
            String desc = "🏠 Jellyfin library\n📄 " + file + (size > 0 ? "\n💾 " + human(size) : "");
            putStreamText(s, desc);
            s.put("url", self + "/jf/video/" + itemId + "/" + enc(msId));
            if (vsubs.length() > 0) s.put("subtitles", vsubs);
            JSONObject hints = new JSONObject();
            hints.put("bingeGroup", "jellyarr-local");
            hints.put("filename", file);
            if (size > 0) hints.put("videoSize", size);
            s.put("behaviorHints", hints);
            out.put(s);
        }
    }


    private JSONObject cinemeta(String type, String imdb) {
        JSONObject d = fetchJson(CINEMETA + "/meta/" + type + "/" + imdb + ".json", 12000, META_TTL_MS);
        return d == null ? null : d.optJSONObject("meta");
    }

    private static String redact(String url) {
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q) + "?...";
    }

    /** GET a JSON document (redirects followed), cached for {@code ttlMs}; null when unreachable. */
    private JSONObject fetchJson(String url, int readTimeoutMs, long ttlMs) {
        long now = System.currentTimeMillis();
        CachedJson hit = jsonCache.get(url);
        if (hit != null && now - hit.at < ttlMs) return hit.json;
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", "Jellyarr-Bridge/1.1");
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "HTTP " + code + " for " + redact(url));
                conn.disconnect();
                return hit != null ? hit.json : null;
            }
            try (InputStream in = conn.getInputStream()) {
                JSONObject o = new JSONObject(new String(readAll(in, 8 * 1024 * 1024), StandardCharsets.UTF_8));
                jsonCache.put(url, new CachedJson(now, o));
                return o;
            } finally {
                conn.disconnect();
            }
        } catch (Throwable t) {
            Log.w(TAG, "fetch " + redact(url) + ": " + t.getMessage());
            return hit != null ? hit.json : null;
        }
    }

    // ------------------------------------------------------------------ release parsing

    private static final Pattern SE = Pattern.compile("(?i)\\bS(\\d{1,2})[ ._-]?E(\\d{1,3})(?:[ ._-]?E?(\\d{1,3}))?\\b");
    private static final Pattern XE = Pattern.compile("(?i)\\b(\\d{1,2})x(\\d{2,3})\\b");
    private static final Pattern SEASON_ONLY = Pattern.compile("(?i)\\b(?:S(\\d{1,2})(?!\\d|[ ._-]?E\\d)|Season[ ._-]?(\\d{1,2}))\\b");

    static boolean fileMatchesEpisode(String path, int season, int episode) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        Matcher m = SE.matcher(name);
        if (m.find()) {
            int s = parseInt(m.group(1));
            int e1 = parseInt(m.group(2));
            int e2 = m.group(3) != null ? parseInt(m.group(3)) : e1;
            return s == season && episode >= e1 && episode <= Math.max(e1, e2);
        }
        Matcher x = XE.matcher(name);
        if (x.find()) return parseInt(x.group(1)) == season && parseInt(x.group(2)) == episode;
        // "Season 2/05 - Title.mkv" style: episode number in the file, season in the folder
        Matcher so = SEASON_ONLY.matcher(path);
        boolean seasonOk = !so.find() || parseInt(so.group(1) != null ? so.group(1) : so.group(2)) == season;
        Matcher ep = Pattern.compile("(?i)(?:^|[ ._\\-\\[(])(?:E|EP|Episode[ ._-]?)?0*" + episode + "(?=[ ._\\-\\])]|$)").matcher(name);
        return seasonOk && ep.find();
    }

    private static String resolutionLabel(int w, int h) {
        if (w >= 3200 || h >= 2000) return "4K";
        if (w >= 1800 || h >= 1000) return "1080p";
        if (w >= 1200 || h >= 700) return "720p";
        if (h > 0) return h + "p";
        return "";
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] readAll(InputStream in, int max) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int r;
        while ((r = in.read(buf)) != -1) {
            b.write(buf, 0, r);
            if (b.size() > max) throw new Exception("response too large");
        }
        return b.toByteArray();
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return "";
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return -1; }
    }

    private static String human(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.US, "%.2f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(Locale.US, "%.0f MB", bytes / (double) (1L << 20));
        return bytes + " B";
    }

    private static String randomHex(int bytes) {
        byte[] raw = new byte[bytes];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
}
