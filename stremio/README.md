# Stremio addon (Jellyarr Bridge)

The addon still runs inside the Jellyarr app (`services/StremioBridge.java`, port 7070) while it is ported here.

Plan: a standalone Rust binary for arm64 Android, released from this repository next to the Jellyfin plugin and
listed in `addons.json` (id `stremio-bridge`). The app downloads it, checks its SHA-256, runs it as a managed
service like the other services, and shows its settings (it serves them over its local HTTP API). The port is
checked against the Java version with recorded requests (Rust Anything's `app record --http`) before the app
switches to it.
