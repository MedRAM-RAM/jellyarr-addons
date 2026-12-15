# Notes for Claude Code (aurel-addons, formerly jellyarr-addons)

Addons for the Aurel Server app (MedRAM-RAM/Aurel), built and released from this one repository. The app reads the
latest release's `addons.json`, downloads newer addons, checks their SHA-256, installs them and shows them in
Settings > Addons.

- `jellyfin/`: C# Jellyfin 10.11 plugin (.NET 9), flat zip `JellyarrSubtitles.dll` + `meta.json`. Kind "jellyfin-plugin".
- `stremio/`: the Stremio/Nuvio addon (Java, Android library). Kind "dex": a zip with `addon.jar` (classes.dex made by
  d8) and `meta.json`; the app loads it with a DexClassLoader and talks to `com.jellyarr.addon.StremioAddon` through
  the `Addon` interface. It plays the Jellyfin library and gives subtitles; no torrents, no catalogs.
- `api/`: the `Addon` / `Host` contract. The same two files live in the app (`app/src/main/java/com/jellyarr/addons/api`).
  Change both together and bump `Addon.API_VERSION` and `api` in `stremio/meta.json`.
- Bump `version` in `jellyfin/meta.json` / `stremio/meta.json` for every change to that addon, or the app will not see it.
- Tests: `./gradlew :stremio:testDebugUnitTest` (needs the Android SDK; set `sdk.dir` in `local.properties`).
  Keep `StremioBridgeTest` green.
- Display names say Aurel (renamed from Jellyarr). Do not rename the ids: `app.jellyarr.bridge`, the plugin GUID, `JellyarrSubtitles.dll`, `com.jellyarr.addon*` and the `jellyarr:` item prefix keep addons installed earlier working and updating.
- `.github/workflows/release.yml` tests, builds and publishes `addons-<run>` on every push to `main` (a pre-release for
  other branches). After pushing, check the "Release addons" run succeeded.
- The Jellyfin token and API keys never appear in a URL or a log line. Nothing here may open a public address.
