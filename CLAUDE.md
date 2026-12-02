# Notes for Claude Code (jellyarr-addons)

- One repo for the Jellyarr addons: `jellyfin/` (C# Jellyfin 10.11 plugin, .NET 9) and `stremio/` (Rust port of the
  app's StremioBridge, in progress).
- `.github/workflows/release.yml` publishes `addons-<run>` with `addons.json` + zips on every push to `main`.
  The app (`services/AddonUpdater.java` in MedRAM-RAM/Jellyarr) reads the latest release's `addons.json`; keep its
  format (`addons[].id/version/url/sha256`) and the zip layout (flat: `JellyarrSubtitles.dll`, `meta.json`).
- Bump `version` in `jellyfin/meta.json` for every plugin change, or the app will not see it as new.
- After pushing, check the "Release addons" run succeeded.
