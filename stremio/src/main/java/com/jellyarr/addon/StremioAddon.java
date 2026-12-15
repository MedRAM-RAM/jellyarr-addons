package com.jellyarr.addon;

import android.content.Context;

import com.jellyarr.addons.api.Addon;
import com.jellyarr.addons.api.Host;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Aurel Stremio addon (formerly Jellyarr) as the app sees it: it plays the Jellyfin library in Stremio, Nuvio and other
 * Stremio-addon players and gives them subtitles. {@link StremioBridge} does the work; this class only maps it to
 * the {@link Addon} contract (describe / settings / actions), so the app can show it without knowing its classes.
 */
public final class StremioAddon implements Addon {

    private Context ctx;
    private Host host;

    @Override
    public void init(Context appContext, Host h) {
        this.ctx = appContext.getApplicationContext();
        this.host = h;
        StremioBridge.setHost(h);
    }

    @Override
    public void start() {
        StremioBridge.getInstance().startIfEnabled(ctx);
    }

    @Override
    public void stop() {
        StremioBridge.getInstance().stop();
    }

    @Override
    public boolean isRunning() {
        return StremioBridge.getInstance().isRunning();
    }

    private String t(String en) { return host == null ? en : host.tr(en); }

    private static JSONObject field(String key, String type, String label, String hint) throws Exception {
        JSONObject f = new JSONObject().put("key", key).put("type", type).put("label", label);
        if (hint != null) f.put("hint", hint);
        return f;
    }

    @Override
    public String describe() {
        try {
            JSONObject d = new JSONObject();
            d.put("name", "Stremio & Nuvio");
            d.put("description", t("Plays your Jellyfin library in Stremio, Nuvio and other Stremio-addon players on your home network, and gives them subtitles."));
            d.put("running", isRunning());
            StremioBridge b = StremioBridge.getInstance();
            if (!StremioBridge.isEnabled(ctx)) d.put("status", t("Off"));
            else if (b.isRunning()) d.put("status", t("Running on port") + " " + StremioBridge.PORT);
            else d.put("status", t("Could not start") + (b.getLastError() != null ? ": " + b.getLastError() : ""));

            JSONArray links = new JSONArray();
            String lan = StremioBridge.getLanManifestUrl(ctx), local = StremioBridge.getLocalManifestUrl(ctx);
            links.put(new JSONObject().put("label", "LAN").put("url", lan));
            if (!lan.equals(local)) links.put(new JSONObject().put("label", t("This phone")).put("url", local));
            d.put("links", links);

            JSONArray groups = new JSONArray();
            JSONArray general = new JSONArray();
            general.put(field("enabled", "bool", t("Addon on"), t("Serves your Jellyfin library and subtitles to Stremio and Nuvio on your home network.")));
            general.put(field("watched_pct", "int", t("Counts as watched after (%)"), t("Share of the movie or episode that must have been played (50 to 100).")));
            general.put(field("watched_min_mb", "int", t("Smallest stretch that counts (MB)"), t("Players also read the end of a file for its index; a read shorter than this never marks a title as watched.")));
            general.put(field("mark_watched", "bool", t("Progress and watched in Jellyfin"), t("Where you are in Stremio / Nuvio is saved in Jellyfin every 30 seconds (continue watching, live Trakt scrobble in the app), and a title played through to the end is shown as watched.")));
            groups.put(new JSONObject().put("title", t("Addon")).put("fields", general));

            JSONArray subs = new JSONArray();
            subs.put(field("subtitles", "bool", t("Subtitles"), t("Jellyfin's own subtitle files plus SubDL, OpenSubtitles and other addons in the languages below.")));
            subs.put(field("sub_langs", "text", t("Subtitle languages"), t("Three-letter codes, in order: ara = Arabic, eng = English, fre = French. Leave empty for every language.")));
            subs.put(field("sub_max", "int", t("Subtitles per language"), t("Most subtitles offered per language (1 to 40).")));
            subs.put(field("sub_verify", "int", t("Check the best N per language"), t("How many per language are downloaded and checked while the list is built (0 to 12; 0 = none).")));
            subs.put(field("sub_budget", "int", t("Checking time limit (seconds)"), t("How long the list may wait for those checks (3 to 40). Slower ones are listed unchecked and finish in the background.")));
            subs.put(field("sub_min_acc", "int", t("Hide checked subtitles below (%)"), t("Checked subtitles that match the video less than this are hidden (0 to 90; 0 = show all).")));
            subs.put(field("sub_sync", "choice", t("Automatic sync"), t("Apply shifts subtitles that are clearly out of sync; Check only reports it; Off never touches them."))
                    .put("options", new JSONArray().put(new JSONArray().put("auto").put(t("Apply"))).put(new JSONArray().put("check").put(t("Check only"))).put(new JSONArray().put("off").put(t("Off")))));
            subs.put(field("sub_hi", "choice", t("Hearing-impaired subtitles"), null)
                    .put("options", new JSONArray().put(new JSONArray().put("any").put(t("Allow"))).put(new JSONArray().put("exclude").put(t("Hide"))).put(new JSONArray().put("prefer").put(t("Prefer")))));
            subs.put(field("sub_titles", "bool", t("Details in the subtitle title"), t("Shows the source, match and sync result in each subtitle's name.")));
            subs.put(field("sub_osv3", "bool", t("OpenSubtitles V3 (free, no key)"), t("The Stremio OpenSubtitles addon as one more source.")));
            subs.put(field("sub_verify_oscom", "bool", t("Check OpenSubtitles.com results"), t("Checking downloads them, which counts against the key's daily quota.")));
            subs.put(field("sub_addons", "area", t("Extra subtitle addons"), t("One addon address per line (up to 5): other Stremio subtitle addons are asked as well.")));
            groups.put(new JSONObject().put("title", t("Subtitles")).put("fields", subs));

            JSONArray keys = new JSONArray();
            keys.put(field("subdl_key", "secret", t("SubDL API key"), t("Free key from subdl.com (your profile page).")).put("test", "subdl"));
            keys.put(field("wyzie_key", "secret", t("Wyzie API key"), t("Key from sub.wyzie.io. Wyzie gathers subtitles from several sources and serves them as UTF-8.")).put("test", "wyzie"));
            keys.put(field("subsource_key", "secret", t("SubSource API key"), t("Free key from subsource.net (your profile page).")).put("test", "subsource"));
            keys.put(field("oscom_key", "secret", t("OpenSubtitles.com API key"), t("Key from opensubtitles.com (consumer / API).")).put("test", "oscom"));
            groups.put(new JSONObject().put("title", t("Subtitle service keys")).put("fields", keys));
            d.put("groups", groups);

            JSONArray actions = new JSONArray();
            actions.put(new JSONObject().put("id", "nuvio_url").put("label", t("OPEN IN NUVIO")));
            actions.put(new JSONObject().put("id", "configure_url").put("label", t("CONFIGURE ON THE WEB")).put("primary", true));
            actions.put(new JSONObject().put("id", "new_key").put("label", t("NEW KEY")).put("danger", true)
                    .put("confirm", t("The old addon URL stops working. Add the new one again in Stremio or Nuvio.")));
            actions.put(new JSONObject().put("id", "activity").put("label", t("ACTIVITY")));
            d.put("actions", actions);
            d.put("warning", t("Anyone who has the addon URL can watch your library, so keep it private. NEW KEY cancels the old URL."));
            return d.toString();
        } catch (Throwable e) {
            return "{}";
        }
    }

    @Override
    public String getSetting(String key) {
        switch (key) {
            case "enabled": return String.valueOf(StremioBridge.isEnabled(ctx));
            case "subtitles": return String.valueOf(StremioBridge.isSubtitlesEnabled(ctx));
            case "sub_langs": return StremioBridge.getSubtitleLangs(ctx);
            case "sub_max": return String.valueOf(StremioBridge.getSubMax(ctx));
            case "sub_verify": return String.valueOf(StremioBridge.getSubVerify(ctx));
            case "sub_budget": return String.valueOf(StremioBridge.getSubBudget(ctx));
            case "sub_min_acc": return String.valueOf(StremioBridge.getSubMinAcc(ctx));
            case "sub_sync": return StremioBridge.getSubSync(ctx);
            case "sub_hi": return StremioBridge.getSubHi(ctx);
            case "sub_titles": return String.valueOf(StremioBridge.isSubTitles(ctx));
            case "mark_watched": return String.valueOf(StremioBridge.isMarkWatched(ctx));
            case "watched_pct": return String.valueOf(StremioBridge.getWatchedPct(ctx));
            case "watched_min_mb": return String.valueOf(StremioBridge.getWatchedMinMb(ctx));
            case "sub_osv3": return String.valueOf(StremioBridge.isOsV3(ctx));
            case "sub_verify_oscom": return String.valueOf(StremioBridge.isVerifyOscom(ctx));
            case "sub_addons": return StremioBridge.getSubAddons(ctx);
            case "subdl_key": return StremioBridge.getSubdlKey(ctx);
            case "wyzie_key": return StremioBridge.getWyzieKey(ctx);
            case "subsource_key": return StremioBridge.getSubsourceKey(ctx);
            case "oscom_key": return StremioBridge.getOscomKey(ctx);
            default: return "";
        }
    }

    @Override
    public String setSetting(String key, String value) {
        boolean on = "true".equals(value);
        String bad = t("This value is not accepted.");
        switch (key) {
            case "enabled": StremioBridge.setEnabled(ctx, on); return null;
            case "subtitles": StremioBridge.setSubtitlesEnabled(ctx, on); return null;
            case "sub_langs": StremioBridge.setSubtitleLangs(ctx, value); return null;
            case "sub_max": return StremioBridge.setSubMax(ctx, value) ? null : t("A number from 1 to 40.");
            case "sub_verify": return StremioBridge.setSubVerify(ctx, value) ? null : t("A number from 0 to 12.");
            case "sub_budget": return StremioBridge.setSubBudget(ctx, value) ? null : t("A number from 3 to 40.");
            case "sub_min_acc": return StremioBridge.setSubMinAcc(ctx, value) ? null : t("A number from 0 to 90.");
            case "sub_sync": StremioBridge.setSubSync(ctx, value); return null;
            case "sub_hi": StremioBridge.setSubHi(ctx, value); return null;
            case "sub_titles": StremioBridge.setSubTitles(ctx, on); return null;
            case "mark_watched": StremioBridge.setMarkWatched(ctx, on); return null;
            case "watched_pct": return StremioBridge.setWatchedPct(ctx, value) ? null : t("A number from 50 to 100.");
            case "watched_min_mb": return StremioBridge.setWatchedMinMb(ctx, value) ? null : t("A number from 1 to 500.");
            case "sub_osv3": StremioBridge.setOsV3(ctx, on); return null;
            case "sub_verify_oscom": StremioBridge.setVerifyOscom(ctx, on); return null;
            case "sub_addons": return StremioBridge.setSubAddons(ctx, value) ? null : t("Each line must be a valid addon address (up to 5).");
            case "subdl_key": return StremioBridge.setSubdlKey(ctx, value) ? null : t("This key does not look right.");
            case "wyzie_key": return StremioBridge.setWyzieKey(ctx, value) ? null : t("This key does not look right.");
            case "subsource_key": return StremioBridge.setSubsourceKey(ctx, value) ? null : t("This key does not look right.");
            case "oscom_key": return StremioBridge.setOscomKey(ctx, value) ? null : t("This key does not look right.");
            default: return bad;
        }
    }

    private static String result(boolean ok, String text) {
        try {
            return new JSONObject().put("ok", ok).put("text", text == null ? "" : text).toString();
        } catch (Throwable e) {
            return "{}";
        }
    }

    @Override
    public String call(String action, String arg) {
        try {
            if (action.startsWith("test:")) {
                String r = StremioBridge.testProvider(action.substring(5), arg);
                return result(r != null && r.toLowerCase(java.util.Locale.ROOT).startsWith("ok"), r);
            }
            switch (action) {
                case "new_key":
                    StremioBridge.regenerateKey(ctx);
                    return result(true, t("New addon URL created. Add it again in Stremio or Nuvio."));
                case "activity": {
                    String a = StremioBridge.getInstance().getActivity(60);
                    return result(true, a.isEmpty() ? t("No activity yet.") : a);
                }
                case "configure_url": return result(true, StremioBridge.configurePageUrl(ctx));
                case "nuvio_url": return result(true, StremioBridge.getManifestUrl(ctx));
                default: return result(false, "unknown action");
            }
        } catch (Throwable e) {
            return result(false, String.valueOf(e.getMessage()));
        }
    }
}
