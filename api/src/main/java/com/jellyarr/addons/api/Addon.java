package com.jellyarr.addons.api;

import android.content.Context;

/**
 * What the Jellyarr app asks of a code addon (a jar with classes.dex loaded from the jellyarr-addons releases).
 * Only JDK and Android types cross this line, so the addon and the app never need each other's classes.
 * The same file lives in the app (MedRAM-RAM/Jellyarr) and here; change both together and bump {@link #API_VERSION}.
 */
public interface Addon {
    int API_VERSION = 1;

    /** Called once after loading (on a worker thread). */
    void init(Context appContext, Host host);

    /** Starts what the addon serves when the user has it switched on. Safe to call again. */
    void start();

    void stop();

    boolean isRunning();

    /**
     * JSON for the Addons screen:
     * <pre>
     * {"name": "...", "description": "...", "running": true, "status": "Running on port 7070",
     *  "links": [{"label": "LAN", "url": "http://..."}],
     *  "groups": [{"title": "Subtitles", "fields": [
     *      {"key": "subtitles", "type": "bool|text|int|choice|secret|area", "label": "...", "hint": "...",
     *       "options": [["auto", "Apply"], ...], "test": "subdl"}]}],
     *  "actions": [{"id": "new_key", "label": "NEW KEY", "confirm": "...", "danger": true}]}
     * </pre>
     */
    String describe();

    /** The saved value of a setting from {@link #describe()}: "true"/"false" for bool, text otherwise. */
    String getSetting(String key);

    /** Saves a setting. Returns null when saved, or a short reason it was refused. */
    String setSetting(String key, String value);

    /**
     * Runs an action ("new_key", "activity", "test:subdl", "configure_url", "nuvio_url", ...).
     * Returns JSON {"ok": true|false, "text": "..."}.
     */
    String call(String action, String arg);
}
