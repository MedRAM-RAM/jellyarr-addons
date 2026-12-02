using System;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Common.Plugins;
using MediaBrowser.Model.Serialization;

namespace Jellyarr.Subtitles
{
    /// <summary>
    /// Adds one subtitle provider to Jellyfin: the subtitle search of the Jellyarr app on the same phone.
    /// Installed, updated and removed by the Jellyarr app; nothing to configure here.
    /// Plugin structure derived from subbuzz (GPLv3, https://github.com/josdion/subbuzz).
    /// </summary>
    public class Plugin : BasePlugin<PluginConfiguration>
    {
        public const string NAME = "Jellyarr Subtitles";

        public Plugin(IApplicationPaths applicationPaths, IXmlSerializer xmlSerializer)
            : base(applicationPaths, xmlSerializer)
        {
            Instance = this;
        }

        public static Plugin? Instance { get; private set; }

        public override string Name => NAME;

        public override string Description => "Subtitles from your Jellyarr app (SubDL, SubSource, Wyzie, OpenSubtitles and your own addons).";

        public override Guid Id => Guid.Parse("9d6c1c52-7a43-4b0e-9d3e-5a1f0c2b7e41");
    }
}
