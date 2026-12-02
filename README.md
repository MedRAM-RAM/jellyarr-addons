# jellyarr-addons

Addons for the [Jellyarr](https://github.com/MedRAM-RAM/Jellyarr) app, in one repository:

| Folder | Addon | Status |
| --- | --- | --- |
| `jellyfin/` | Jellyarr Subtitles, a Jellyfin plugin that adds the app's subtitle sources to Jellyfin's subtitle search | released |
| `stremio/` | Jellyarr Bridge, the Stremio / Nuvio addon | being moved out of the app |

Every push to `main` builds the addons and publishes a release (`addons-<run>`) with one zip per addon and an
`addons.json` index. The app reads `releases/latest/download/addons.json` at most every 12 hours, downloads newer
addons, checks their SHA-256 and installs them by itself. Bump `version` in `jellyfin/meta.json` for a new plugin
release.

The app can only download from this repository while it is public.
