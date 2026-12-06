package com.jellyarr.addon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;


import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Map;
import java.util.Set;

/** The addon over real HTTP: what Stremio and Nuvio see, and how fast the subtitle list comes. */
public class StremioBridgeTest {


    /** A Context with in-memory preferences (the SDK stubs return defaults, so nothing else is needed). */
    private static final class FakeContext extends ContextWrapper {
        private final Map<String, Object> values = new HashMap<>();
        private final SharedPreferences prefs = new SharedPreferences() {
            @Override public Map<String, ?> getAll() { return new HashMap<>(values); }
            @Override public String getString(String k, String d) { Object v = values.get(k); return v instanceof String ? (String) v : d; }
            @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }
            @Override public int getInt(String k, int d) { Object v = values.get(k); if (v != null && !(v instanceof Integer)) throw new ClassCastException(); return v == null ? d : (Integer) v; }
            @Override public long getLong(String k, long d) { Object v = values.get(k); return v instanceof Long ? (Long) v : d; }
            @Override public float getFloat(String k, float d) { return d; }
            @Override public boolean getBoolean(String k, boolean d) { Object v = values.get(k); return v instanceof Boolean ? (Boolean) v : d; }
            @Override public boolean contains(String k) { return values.containsKey(k); }
            @Override public Editor edit() {
                return new Editor() {
                    private final Map<String, Object> pending = new HashMap<>();
                    @Override public Editor putString(String k, String v) { pending.put(k, v); return this; }
                    @Override public Editor putStringSet(String k, Set<String> v) { return this; }
                    @Override public Editor putInt(String k, int v) { pending.put(k, v); return this; }
                    @Override public Editor putLong(String k, long v) { pending.put(k, v); return this; }
                    @Override public Editor putFloat(String k, float v) { return this; }
                    @Override public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }
                    @Override public Editor remove(String k) { pending.put(k, null); return this; }
                    @Override public Editor clear() { values.clear(); return this; }
                    @Override public boolean commit() { apply(); return true; }
                    @Override public void apply() {
                        for (Map.Entry<String, Object> e : pending.entrySet()) {
                            if (e.getValue() == null) values.remove(e.getKey()); else values.put(e.getKey(), e.getValue());
                        }
                    }
                };
            }
            @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
            @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        };

        FakeContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private ServerSocket fake;
    private Context ctx;
    private String key;

    /** A minimal HTTP server: /subdl answers at once, /wyzie after 8 seconds. */
    private void serveFake() throws Exception {
        fake = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!fake.isClosed()) {
                try {
                    final Socket s = fake.accept();
                    new Thread(() -> {
                        try (Socket sock = s) {
                            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(sock.getInputStream()));
                            String line = r.readLine();
                            String h;
                            while ((h = r.readLine()) != null && !h.isEmpty()) { }
                            String body;
                            if (line != null && line.contains("/wyzie")) {
                                Thread.sleep(8000);
                                body = "[]";
                            } else {
                                body = "{\"status\":true,\"subtitles\":[{\"url\":\"/subtitle/111-222.zip\",\"language\":\"EN\","
                                        + "\"release_name\":\"Movie.2020.1080p\"}]}";
                            }
                            byte[] b = body.getBytes(StandardCharsets.UTF_8);
                            OutputStream o = sock.getOutputStream();
                            o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                            o.write(b);
                            o.flush();
                        } catch (Throwable ignored) { }
                    }).start();
                } catch (Throwable e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @Before
    public void setUp() throws Exception {
        ctx = new FakeContext();
        serveFake();
        int port = fake.getLocalPort();
        StremioBridge.subdlApi = "http://127.0.0.1:" + port + "/subdl";
        StremioBridge.wyzieApi = "http://127.0.0.1:" + port + "/wyzie";

        StremioBridge.setSubdlKey(ctx, "abcdefghij1234567890");
        StremioBridge.setWyzieKey(ctx, "abcdefghij1234567890");
        StremioBridge.setOsV3(ctx, false);
        StremioBridge.setSubVerify(ctx, "0");
        StremioBridge.setSubtitleLangs(ctx, "eng");
        key = StremioBridge.getKey(ctx);
        StremioBridge.getInstance().start(ctx);
    }

    @After
    public void tearDown() throws Exception {
        StremioBridge.getInstance().stop();
        fake.close();
    }

    private static String get(String url, String host) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("Host", host);
        c.setConnectTimeout(3000);
        c.setReadTimeout(30000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            return o.toString("UTF-8");
        }
    }

    private String base() { return "http://127.0.0.1:" + StremioBridge.PORT + "/" + key; }

    @Test
    public void manifestHasWhatStremioNeeds() throws Exception {
        JSONObject m = new JSONObject(get(base() + "/manifest.json", "127.0.0.1:7070"));
        for (String k : new String[]{"id", "version", "name", "description", "resources", "types", "catalogs"}) {
            assertTrue("manifest." + k, m.has(k));
        }
        JSONArray cats = m.getJSONArray("catalogs");
        assertTrue(cats.length() > 0);
        for (int i = 0; i < cats.length(); i++) {
            JSONObject cat = cats.getJSONObject(i);
            assertTrue(cat.has("type") && cat.has("id") && cat.has("name"));
        }
        assertFalse("an SVG logo is not shown by Stremio", m.optString("logo").endsWith(".svg"));
    }

    @Test
    public void manifestOffersOnlyTheJellyfinLibraryAndSubtitles() throws Exception {
        JSONObject m = new JSONObject(get(base() + "/manifest.json", "127.0.0.1:7070"));
        JSONArray cats = m.getJSONArray("catalogs");
        assertEquals(2, cats.length());
        for (int i = 0; i < cats.length(); i++) {
            assertTrue(cats.getJSONObject(i).getString("id").startsWith("jellyarr-"));
        }
        assertFalse("no torrent text in the description", m.getString("description").toLowerCase().contains("torrent"));
        // no torrent playback route any more
        try {
            get(base() + "/play/abc", "127.0.0.1:7070");
            org.junit.Assert.fail("/play must not exist");
        } catch (java.io.IOException expected) {
            // 404
        }
    }

    @Test
    public void linksKeepTheHostTheClientUsed() {
        assertEquals("127.0.0.1", StremioBridge.publicHost("127.0.0.1:7070", "192.168.1.5"));
        assertEquals("localhost", StremioBridge.publicHost("localhost:7070", "192.168.1.5"));
        assertEquals("192.168.1.5", StremioBridge.publicHost("192.168.1.5:7070", "10.0.0.2"));
        assertEquals("[::1]", StremioBridge.publicHost("[::1]:7070", "192.168.1.5"));
        assertEquals("192.168.1.5", StremioBridge.publicHost("", "192.168.1.5"));
    }

    @Test
    public void subtitleListDoesNotWaitForTheSlowestSource() throws Exception {
        long t0 = System.currentTimeMillis();
        JSONObject r = new JSONObject(get(base() + "/subtitles/movie/tt0133093.json", "127.0.0.1:7070"));
        long took = System.currentTimeMillis() - t0;
        JSONArray subs = r.getJSONArray("subtitles");
        assertEquals(1, subs.length());
        assertTrue("took " + took + " ms", took < 5000);
        // the link points at this phone, as asked
        assertTrue(subs.getJSONObject(0).getString("url").startsWith("http://127.0.0.1:7070/" + key + "/sub/t/"));
    }

    @Test
    public void jellyfinPluginRouteAnswersOneLanguageWithLinksToThisPhone() throws Exception {
        JSONObject r = new JSONObject(get("http://127.0.0.1:" + StremioBridge.PORT
                + "/jellyfin/subtitles/movie/tt0133093.json?lang=eng&filename=The.Matrix.1999.1080p.mkv", "127.0.0.1:7070"));
        JSONArray subs = r.getJSONArray("subtitles");
        assertEquals(1, subs.length());
        JSONObject first = subs.getJSONObject(0);
        assertEquals("eng", first.getString("lang"));
        assertTrue(first.getString("url").startsWith("http://127.0.0.1:7070/" + key + "/sub/t/"));
    }

    @Test
    public void jellyfinPluginRouteRejectsBadTitles() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + StremioBridge.PORT
                + "/jellyfin/subtitles/movie/not-an-id.json?lang=eng").openConnection();
        assertEquals(400, c.getResponseCode());
    }

    @Test
    public void preflightFromAWebPlayerIsAllowedForThePrivateNetwork() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + "/manifest.json").openConnection();
        c.setRequestMethod("OPTIONS");
        c.setRequestProperty("Origin", "https://web.stremio.com");
        c.setRequestProperty("Access-Control-Request-Private-Network", "true");
        assertEquals(204, c.getResponseCode());
        assertEquals("true", c.getHeaderField("Access-Control-Allow-Private-Network"));
        assertEquals("*", c.getHeaderField("Access-Control-Allow-Origin"));
    }

    @Test
    public void streamTextIsOnlyInDescription() throws Exception {
        JSONObject stream = new JSONObject().put("name", "Jellyarr").put("title", "old");
        StremioBridge.putStreamText(stream, "Movie.2020.1080p\n👤 12");
        assertTrue(stream.has("description"));
        assertFalse("Stremio's core rejects a stream with both title and description", stream.has("title"));
        assertEquals("Jellyarr", stream.getString("name"));
    }

    private static Callable<List<String>> job(final long delayMs, final String... items) {
        return () -> {
            Thread.sleep(delayMs);
            List<String> l = new ArrayList<>();
            for (String i : items) l.add(i);
            return l;
        };
    }

    @Test
    public void progressiveCollectionAnswersShortlyAfterTheFirstUsefulSource() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            List<Callable<List<String>>> jobs = new ArrayList<>();
            jobs.add(job(0));                      // answers with nothing, at once
            jobs.add(job(200, "fast"));            // first useful answer
            jobs.add(job(6000, "slow"));           // still searching
            int[] st = new int[2];
            long t0 = System.currentTimeMillis();
            List<String> got = StremioBridge.collectProgressive(jobs, pool, 300, t0 + 10000, st);
            long took = System.currentTimeMillis() - t0;
            assertEquals(1, got.size());
            assertEquals("fast", got.get(0));
            assertEquals(1, st[0]);
            assertEquals(1, st[1]);
            assertTrue("took " + took + " ms", took < 2000);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void progressiveCollectionGivesLaterSourcesTheirGraceAndStopsAtTheHardEnd() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            List<Callable<List<String>>> jobs = new ArrayList<>();
            jobs.add(job(100, "a"));
            jobs.add(job(400, "b"));               // inside the grace
            jobs.add(job(5000, "never"));
            int[] st = new int[2];
            long t0 = System.currentTimeMillis();
            List<String> got = StremioBridge.collectProgressive(jobs, pool, 800, t0 + 3000, st);
            assertEquals(2, got.size());
            assertTrue((System.currentTimeMillis() - t0) < 2500);

            jobs = new ArrayList<>();
            jobs.add(job(5000, "late"));
            t0 = System.currentTimeMillis();
            got = StremioBridge.collectProgressive(jobs, pool, 800, t0 + 700, st);
            assertEquals(0, got.size());
            assertTrue((System.currentTimeMillis() - t0) < 1800);
        } finally {
            pool.shutdownNow();
        }
    }


    @Test
    public void watchedToEndNeedsARealStretchNearTheEnd() {
        long mb = 1024 * 1024, total = 1000 * mb;
        org.junit.Assert.assertTrue(StremioBridge.watchedToEnd(0, 950 * mb, total));
        org.junit.Assert.assertTrue(StremioBridge.watchedToEnd(500 * mb, 460 * mb, total));
        // players read the file's tail for its index: small, must not count
        org.junit.Assert.assertFalse(StremioBridge.watchedToEnd(999 * mb, 1 * mb, total));
        org.junit.Assert.assertFalse(StremioBridge.watchedToEnd(0, 300 * mb, total));
        org.junit.Assert.assertFalse(StremioBridge.watchedToEnd(0, 950 * mb, -1));
    }

    @Test
    public void titlesWithoutImdbAreFoundByNameAndYear() {
        org.junit.Assert.assertEquals(StremioBridge.nameKey("Amélie", 2001), StremioBridge.nameKey("amelie!", 2001));
        org.junit.Assert.assertNotEquals(StremioBridge.nameKey("Dune", 1984), StremioBridge.nameKey("Dune", 2021));
        org.junit.Assert.assertNull(StremioBridge.nameKey("!!!", 2000));
        org.junit.Assert.assertEquals(2019, StremioBridge.yearOf("2019-2023"));
        org.junit.Assert.assertEquals(0, StremioBridge.yearOf(""));
    }

    @Test
    public void watchedThresholdIsConfigurable() {
        long mb = 1024 * 1024, total = 1000 * mb;
        org.junit.Assert.assertTrue(StremioBridge.watchedToEnd(0, 800 * mb, total, 75, 4));
        org.junit.Assert.assertFalse(StremioBridge.watchedToEnd(0, 800 * mb, total, 90, 4));
        org.junit.Assert.assertFalse(StremioBridge.watchedToEnd(0, 800 * mb, total, 75, 900));
    }

    @Test public void jellyfinRequestsCarryTheAuthorizationHeader() {
        java.util.Map<String, String> h = new java.util.HashMap<>();
        StremioBridge.jfAuth(h, "tok");
        org.junit.Assert.assertEquals("tok", h.get("X-Emby-Token"));
        org.junit.Assert.assertTrue(h.get("Authorization").startsWith("MediaBrowser "));
        org.junit.Assert.assertTrue(h.get("Authorization").contains("Token=\"tok\""));
    }

    @Test public void positionFromBytes() {
        org.junit.Assert.assertEquals(0, StremioBridge.positionTicks(0, 1000, 600));
        org.junit.Assert.assertEquals(300, StremioBridge.positionTicks(500, 1000, 600));
        org.junit.Assert.assertEquals(600, StremioBridge.positionTicks(2000, 1000, 600));
        org.junit.Assert.assertEquals(0, StremioBridge.positionTicks(500, 0, 600));
    }
}
