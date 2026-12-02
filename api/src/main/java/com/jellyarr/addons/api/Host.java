package com.jellyarr.addons.api;

import android.content.Context;

/** What the app lends to an addon. Kept to what is really needed. */
public interface Host {
    /** The phone's address on the home network, or null. */
    String lanIp();

    /** A token for the local Jellyfin, or throws when it is not ready. Never put it in a URL or a log line. */
    String jellyfinToken(Context c) throws Exception;

    /** The text in the app's language (English when there is no translation). */
    String tr(String english);
}
