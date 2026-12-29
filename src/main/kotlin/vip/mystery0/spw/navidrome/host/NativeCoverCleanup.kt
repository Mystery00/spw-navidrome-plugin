package vip.mystery0.spw.navidrome.host

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** 卸载时宿主仍在解码，则等待它交还锁再核对封面所有权。限制等待时间，避免长期持有插件。 */
internal object NativeCoverCleanup {
    @JvmStatic
    fun schedule(lock: Mutex, clear: NativePresentation.Current) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                if (withTimeoutOrNull(10_000L) { lock.withLock { clear.check() } } == null) {
                    System.err.println("[SPW Navidrome] Native cover cleanup timed out")
                }
            } catch (e: Exception) {
                System.err.println(
                    "[SPW Navidrome] Native cover cleanup failed: " + e.javaClass.simpleName,
                )
            }
        }
    }
}
