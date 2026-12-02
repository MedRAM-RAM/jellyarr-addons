using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Library;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Controller.Subtitles;
using MediaBrowser.Model.Providers;
using Microsoft.Extensions.Logging;

namespace Jellyarr.Subtitles
{
    /// <summary>
    /// Jellyfin's "search for subtitles" asks the Jellyarr app on this phone, which queries its sources
    /// (SubDL, Wyzie, SubSource, OpenSubtitles, other Stremio subtitle addons) and ranks the answers.
    /// Search and download both stay on 127.0.0.1.
    /// </summary>
    public class JellyarrSubtitleProvider : ISubtitleProvider, IHasOrder
    {
        private static readonly HttpClient Http = new HttpClient { Timeout = TimeSpan.FromSeconds(25) };

        private readonly ILogger<JellyarrSubtitleProvider> _logger;
        private readonly ILibraryManager _libraryManager;

        public JellyarrSubtitleProvider(ILogger<JellyarrSubtitleProvider> logger, ILibraryManager libraryManager)
        {
            _logger = logger;
            _libraryManager = libraryManager;
        }

        public string Name => "Jellyarr";

        public int Order => 0;

        public IEnumerable<VideoContentType> SupportedMediaTypes =>
            new List<VideoContentType> { VideoContentType.Episode, VideoContentType.Movie };

        private static string BridgeBase()
        {
            string url = Plugin.Instance?.Configuration.BridgeUrl ?? "http://127.0.0.1:7070";
            return url.TrimEnd('/');
        }

        /// <summary>Only the addon on this phone is ever contacted.</summary>
        private static bool IsLoopback(Uri uri)
            => uri.IsAbsoluteUri && uri.IsLoopback && (uri.Scheme == Uri.UriSchemeHttp);

        public async Task<IEnumerable<RemoteSubtitleInfo>> Search(SubtitleSearchRequest request, CancellationToken cancellationToken)
        {
            var found = new List<RemoteSubtitleInfo>();
            try
            {
                BaseItem? item = request.MediaPath == null ? null : _libraryManager.FindByPath(request.MediaPath, false);
                string? imdb = null;
                string type;
                string id;
                if (request.ContentType == VideoContentType.Episode)
                {
                    type = "series";
                    var episode = item as Episode;
                    episode?.Series?.ProviderIds.TryGetValue("Imdb", out imdb);
                    if (string.IsNullOrWhiteSpace(imdb) || request.ParentIndexNumber == null || request.IndexNumber == null)
                    {
                        _logger.LogInformation("Jellyarr subtitles: the episode has no IMDb id, season or number, nothing to search.");
                        return found;
                    }
                    id = imdb + ":" + request.ParentIndexNumber.Value.ToString(CultureInfo.InvariantCulture)
                         + ":" + request.IndexNumber.Value.ToString(CultureInfo.InvariantCulture);
                }
                else
                {
                    type = "movie";
                    (item as Movie)?.ProviderIds.TryGetValue("Imdb", out imdb);
                    if (string.IsNullOrWhiteSpace(imdb))
                    {
                        _logger.LogInformation("Jellyarr subtitles: the movie has no IMDb id, nothing to search.");
                        return found;
                    }
                    id = imdb!;
                }

                string fileName = item?.Path == null ? string.Empty : Path.GetFileName(item.Path);
                string lang = string.IsNullOrWhiteSpace(request.Language) ? string.Empty : request.Language;
                string url = BridgeBase() + "/jellyfin/subtitles/" + type + "/" + Uri.EscapeDataString(id) + ".json"
                             + "?lang=" + Uri.EscapeDataString(lang)
                             + "&filename=" + Uri.EscapeDataString(fileName);
                if (!IsLoopback(new Uri(url))) return found;

                using var response = await Http.GetAsync(url, cancellationToken).ConfigureAwait(false);
                if (!response.IsSuccessStatusCode)
                {
                    _logger.LogInformation("Jellyarr subtitles: the app answered HTTP {Code}. Is the Jellyarr addon turned on?", (int)response.StatusCode);
                    return found;
                }

                string json = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
                using var doc = JsonDocument.Parse(json);
                if (!doc.RootElement.TryGetProperty("subtitles", out var list) || list.ValueKind != JsonValueKind.Array) return found;

                foreach (var s in list.EnumerateArray())
                {
                    string? link = s.TryGetProperty("url", out var u) ? u.GetString() : null;
                    string sublang = s.TryGetProperty("lang", out var l) ? (l.GetString() ?? lang) : lang;
                    string title = s.TryGetProperty("title", out var t) ? (t.GetString() ?? string.Empty) : string.Empty;
                    if (string.IsNullOrEmpty(link)) continue;

                    // title: line 1 "[fit]" line 2 "[Provider] release name"
                    string[] lines = title.Split('\n');
                    string fit = lines.Length > 0 ? lines[0].Trim() : string.Empty;
                    string source = lines.Length > 1 ? lines[1].Trim() : string.Empty;

                    found.Add(new RemoteSubtitleInfo
                    {
                        Id = Encode(sublang, link!),
                        ProviderName = Name,
                        Name = string.IsNullOrEmpty(source) ? "Jellyarr" : source,
                        Comment = fit,
                        Format = "srt",
                        ThreeLetterISOLanguageName = sublang
                    });
                }

                _logger.LogInformation("Jellyarr subtitles: {Count} found for {Id} [{Lang}].", found.Count, id, lang);
            }
            catch (Exception e)
            {
                _logger.LogWarning(e, "Jellyarr subtitles: search failed: {Message}", e.Message);
            }

            return found;
        }

        public async Task<SubtitleResponse> GetSubtitles(string id, CancellationToken cancellationToken)
        {
            Decode(id, out string lang, out string link);
            var uri = new Uri(link);
            if (!IsLoopback(uri)) throw new InvalidOperationException("Jellyarr subtitles are only downloaded from this phone.");

            using var response = await Http.GetAsync(uri, cancellationToken).ConfigureAwait(false);
            response.EnsureSuccessStatusCode();
            byte[] bytes = await response.Content.ReadAsByteArrayAsync(cancellationToken).ConfigureAwait(false);

            return new SubtitleResponse
            {
                Language = lang,
                Format = "srt",
                IsForced = false,
                Stream = new MemoryStream(bytes)
            };
        }

        private static string Encode(string lang, string link)
            => Convert.ToBase64String(Encoding.UTF8.GetBytes(lang + "|" + link)).Replace('+', '-').Replace('/', '_').TrimEnd('=');

        private static void Decode(string id, out string lang, out string link)
        {
            string b64 = id.Replace('-', '+').Replace('_', '/');
            b64 = b64.PadRight(b64.Length + (4 - b64.Length % 4) % 4, '=');
            string text = Encoding.UTF8.GetString(Convert.FromBase64String(b64));
            int bar = text.IndexOf('|');
            if (bar <= 0) throw new FormatException("Invalid subtitle id");
            lang = text.Substring(0, bar);
            link = text.Substring(bar + 1);
        }
    }
}
