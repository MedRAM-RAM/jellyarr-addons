using MediaBrowser.Model.Plugins;

namespace Jellyarr.Subtitles
{
    public class PluginConfiguration : BasePluginConfiguration
    {
        /// <summary>The Jellyarr addon on this phone. Only loopback addresses are used.</summary>
        public string BridgeUrl { get; set; } = "http://127.0.0.1:7070";
    }
}
