package vip.mystery0.spw.navidrome.host

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

/** 为 SPW 原生音乐库中的 Navidrome 占位文件提供按需歌词。 */
@Extension
class NavidromePlaybackExtension : PlaybackExtensionPoint {
    override fun onBeforeLoadLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? {
        val current = activeResolver ?: return null
        val path = mediaItem.path
        if (path.isBlank() || !current.ownsPath(path)) {
            return null
        }
        return current.resolveLyrics(path)
    }

    companion object {
        @Volatile private var activeResolver: StubMediaResolver? = null

        @JvmStatic
        fun bind(resolver: StubMediaResolver?) {
            activeResolver = resolver
        }
    }
}
