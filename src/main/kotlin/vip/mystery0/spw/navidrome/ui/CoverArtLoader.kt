package vip.mystery0.spw.navidrome.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import vip.mystery0.spw.navidrome.AppSession

/** 先读编码图像尺寸，再分配像素；防止服务器忽略 size 后一次解码超大原图。 */
internal fun decodeCover(bytes: ByteArray, size: Int): ImageBitmap =
    Image.makeFromEncoded(bytes).use { image ->
        require(
            image.width > 0 &&
                image.height > 0 &&
                image.width.toLong() * image.height <= 4_194_304L,
        )
        require(size > 0)
        val longest = maxOf(image.width, image.height)
        if (longest <= size) return@use image.toComposeImageBitmap()
        // 服务器可能忽略尺寸参数，可见行和 LRU 都只持有目标尺寸的位图。
        val width = (image.width.toLong() * size / longest).toInt().coerceAtLeast(1)
        val height = (image.height.toLong() * size / longest).toInt().coerceAtLeast(1)
        Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.drawImageRect(
                image,
                Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                Rect.makeWH(width.toFloat(), height.toFloat()),
                SamplingMode.LINEAR,
                null,
                true,
            )
            surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
        }
    }

/** 会话内共享解码结果。缓存与任务表只在短临界区访问，网络与解码均在专用线程执行。 */
internal class CoverArtLoader(
    initialEpoch: Long,
    private val fetch: (String, Int, Long) -> ByteArray,
    private val maxEntries: Int = 140,
    private val maxBytes: Long = 24L * 1024 * 1024,
) : AutoCloseable {
    constructor(session: AppSession) : this(session.epoch(), session::fetchCover)

    private data class Key(val epoch: Long, val id: String, val size: Int)

    private class Flight {
        val result = CompletableDeferred<ImageBitmap?>()
        lateinit var task: FutureTask<Unit>
        var listeners = 0
    }

    private val workers =
        ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
            Thread(work, "navidrome-covers").apply { isDaemon = true }
        }
    private val cache = LinkedHashMap<Key, ImageBitmap>(16, .75f, true)
    private val failed = LinkedHashSet<Key>()
    private val flights = mutableMapOf<Key, Flight>()
    private var bytesUsed = 0L
    private var closed = false
    var epoch by mutableLongStateOf(initialEpoch)
        private set

    var revision by mutableIntStateOf(0)
        private set

    @Synchronized
    fun cached(expectedEpoch: Long, id: String, size: Int): ImageBitmap? =
        cache[Key(expectedEpoch, id, size)]

    suspend fun load(expectedEpoch: Long, id: String, size: Int): ImageBitmap? {
        val key = Key(expectedEpoch, id, size)
        val flight =
            synchronized(this) {
                if (closed || expectedEpoch != epoch || id.isBlank() || key in failed) return null
                cache[key]?.let {
                    return it
                }
                val shared =
                    flights[key]
                        ?: Flight().also { entry ->
                            entry.task = FutureTask { fetchAndDecode(key, entry) }
                            flights[key] = entry
                            workers.execute(entry.task)
                        }
                shared.listeners++
                shared
            }
        try {
            return flight.result.await()
        } finally {
            synchronized(this) {
                flight.listeners--
                if (
                    flight.listeners == 0 && flights[key] === flight && workers.remove(flight.task)
                ) {
                    flights.remove(key)
                    flight.task.cancel(false)
                    flight.result.cancel()
                }
            }
        }
    }

    private fun fetchAndDecode(key: Key, entry: Flight) {
        val image =
            try {
                decodeCover(fetch(key.id, key.size, key.epoch), key.size)
            } catch (e: Exception) {
                null
            } catch (e: LinkageError) {
                System.err.println("[SPW Navidrome] Thumbnail decoder is unavailable")
                null
            }
        synchronized(this) {
            if (flights[key] !== entry) return
            flights.remove(key)
            if (image == null) {
                failed.add(key)
                if (failed.size > 512) failed.remove(failed.first())
            } else {
                cache[key] = image
                bytesUsed += image.width.toLong() * image.height * 4
                val iterator = cache.values.iterator()
                while (bytesUsed > maxBytes || cache.size > maxEntries) {
                    val oldest = iterator.next()
                    bytesUsed -= oldest.width.toLong() * oldest.height * 4
                    iterator.remove()
                }
            }
            entry.result.complete(image)
        }
    }

    @Synchronized
    fun clearFailures() {
        failed.clear()
        revision++
    }

    @Synchronized
    fun invalidate(newEpoch: Long) {
        epoch = newEpoch
        revision++
        val previous = flights.values.toList()
        flights.clear()
        cache.clear()
        failed.clear()
        bytesUsed = 0
        for (entry in previous) {
            entry.task.cancel(true)
            entry.result.cancel()
        }
        workers.purge()
    }

    @Synchronized
    override fun close() {
        closed = true
        invalidate(epoch)
        workers.shutdownNow()
    }
}

@Composable
internal fun rememberCoverBitmap(loader: CoverArtLoader, coverId: String, size: Int): ImageBitmap? {
    val epoch = loader.epoch
    val revision = loader.revision
    var image by
        remember(loader, epoch, revision, coverId, size) {
            mutableStateOf(loader.cached(epoch, coverId, size))
        }
    LaunchedEffect(loader, epoch, revision, coverId, size) {
        if (image == null && coverId.isNotBlank()) {
            val loaded = loader.load(epoch, coverId, size)
            if (loader.epoch == epoch && loader.revision == revision) image = loaded
        }
    }
    return image
}
