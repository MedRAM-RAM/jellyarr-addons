# jellyarr-addons

Addons for the [Jellyarr](https://github.com/MedRAM-RAM/Jellyarr) app, in one repository. The app installs and updates
them by itself (Settings > Addons), so there is nothing to download here by hand.

| Folder | Addon | What it does |
| --- | --- | --- |
| `jellyfin/` | Jellyarr Subtitles (Jellyfin plugin) | Adds the app's subtitle sources to Jellyfin's own subtitle search |
| `stremio/` | Stremio & Nuvio | Plays your Jellyfin library in Stremio, Nuvio and other Stremio-addon players and gives them subtitles (SubDL, Wyzie, SubSource, OpenSubtitles), checked and synced to the file |
| `api/` | Contract | The `Addon` interface between the app and a code addon |

Every push to `main` tests and builds the addons and publishes a release (`addons-<run>`) with one zip per addon and an
`addons.json` index. The app reads `releases/latest/download/addons.json` at most every 12 hours, downloads newer addons,
checks their SHA-256 and installs them.
