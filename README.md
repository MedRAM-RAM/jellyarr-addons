# aurel-addons

Addons for the [Aurel Server](https://github.com/MedRAM-RAM/Aurel) app (formerly Jellyarr), in one repository. The app installs and updates
them by itself (Settings > Addons), so there is nothing to download here by hand.

| Folder | Addon | What it does |
| --- | --- | --- |
| `jellyfin/` | Aurel Subtitles (Jellyfin plugin) | Adds the app's subtitle sources to Jellyfin's own subtitle search |
| `stremio/` | Aurel: Stremio & Nuvio | Plays your Jellyfin library in Stremio, Nuvio and other Stremio-addon players and gives them subtitles (SubDL, Wyzie, SubSource, OpenSubtitles), checked and synced to the file |
| `api/` | Contract | The `Addon` interface between the app and a code addon |

Every push to `main` tests and builds the addons and publishes a release (`addons-<run>`) with one zip per addon and an
`addons.json` index. The app reads `releases/latest/download/addons.json` at most every 12 hours, downloads newer addons,
checks their SHA-256 and installs them.


## Renamed from Jellyarr

The addons were called Jellyarr. Only the names people see changed: the addon id (`app.jellyarr.bridge`), the Jellyfin plugin GUID, the `JellyarrSubtitles.dll` file and the `com.jellyarr.addon` classes stay as they were, so addons installed earlier keep working and update from the new releases.
