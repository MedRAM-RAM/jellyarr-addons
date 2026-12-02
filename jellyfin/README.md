# Jellyarr Subtitles (Jellyfin plugin)

A small Jellyfin 10.11 plugin that adds one subtitle provider, **Jellyarr**. When you use Jellyfin's *Search for
subtitles*, it asks the Jellyarr app on the same phone (`http://127.0.0.1:7070/jellyfin/subtitles/...`), which queries
SubDL, Wyzie, SubSource, OpenSubtitles and any other Stremio subtitle addon you added, ranks the results and serves
the files. The Jellyarr app installs, updates and removes this plugin (Settings > Stremio & Nuvio).

The project layout, the Jellyfin package references and the way a provider is registered come from
[subbuzz](https://github.com/josdion/subbuzz) by josdion (GPLv3); this plugin is GPLv3 as well (see `LICENSE`).

Build: `dotnet build -c Release JellyarrSubtitles.csproj` (done in CI by `.github/workflows/plugin.yml`).
