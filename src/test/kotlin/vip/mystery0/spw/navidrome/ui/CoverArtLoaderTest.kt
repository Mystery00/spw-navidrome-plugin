package vip.mystery0.spw.navidrome.ui

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** 用合成 PNG 走实际解码路径，验证尺寸、共享任务、内存上限与会话隔离。 */
object CoverArtLoaderTest {
    private fun png(width: Int = 8, height: Int = 6): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(2, 1, 0xff3264a8.toInt())
        return ByteArrayOutputStream().use { bytes ->
            check(ImageIO.write(image, "png", bytes))
            bytes.toByteArray()
        }
    }

    fun verifyDecoder() {
        val decoded = decodeCover(png(), 96)
        check(decoded.width == 8 && decoded.height == 6)
        val pixels = IntArray(1)
        decoded.readPixels(pixels, startX = 2, startY = 1, width = 1, height = 1)
        check(pixels.single() == 0xff3264a8.toInt())
        val small = decodeCover(png(1600, 900), 96)
        check(small.width == 96 && small.height == 54)
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        verifyDecoder()
        val bytes = png()
        val count = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        CoverArtLoader(
                1L,
                { _, _, _ ->
                    check(Thread.currentThread().isDaemon)
                    check(Thread.currentThread().name.startsWith("navidrome-covers"))
                    count.incrementAndGet()
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    bytes
                },
                maxEntries = 2,
            )
            .use { loader ->
                val first = async(start = CoroutineStart.UNDISPATCHED) { loader.load(1, "a", 96) }
                val second = async(start = CoroutineStart.UNDISPATCHED) { loader.load(1, "a", 96) }
                check(entered.await(5, TimeUnit.SECONDS))
                first.cancelAndJoin()
                release.countDown()
                val a = withTimeout(5000) { checkNotNull(second.await()) }
                check(loader.load(1, "a", 96) === a && count.get() == 1)
                loader.load(1, "a", 300)
                loader.load(1, "a", 96)
                loader.load(1, "b", 96)
                loader.load(1, "a", 300)
                check(count.get() == 4)
                loader.invalidate(2)
                check(loader.load(1, "a", 96) == null)
                check(loader.load(2, "a", 96) !== a && count.get() == 5)
            }
        val attempts = AtomicInteger()
        CoverArtLoader(
                5L,
                { _, _, _ ->
                    if (attempts.incrementAndGet() == 1)
                        throw IOException("Synthetic unavailable cover")
                    bytes
                },
                maxBytes = 100,
            )
            .use { loader ->
                check(loader.load(5, "bad", 96) == null)
                check(loader.load(5, "bad", 96) == null && attempts.get() == 1)
                loader.clearFailures()
                check(loader.load(5, "bad", 96) != null && attempts.get() == 2)
                check(loader.load(5, "bad", 96) != null && attempts.get() == 3)
            }
        val started = CountDownLatch(4)
        val gate = CountDownLatch(1)
        val queued = AtomicInteger()
        CoverArtLoader(
                1L,
                { id, _, _ ->
                    if (id == "queued") queued.incrementAndGet()
                    started.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                    bytes
                },
            )
            .use { loader ->
                val active =
                    (1..4).map {
                        async(start = CoroutineStart.UNDISPATCHED) { loader.load(1, "id-$it", 96) }
                    }
                check(started.await(5, TimeUnit.SECONDS))
                val outside =
                    async(start = CoroutineStart.UNDISPATCHED) { loader.load(1, "queued", 96) }
                outside.cancelAndJoin()
                loader.invalidate(2)
                gate.countDown()
                active.forEach { it.join() }
                check(queued.get() == 0 && loader.cached(2, "id-1", 96) == null)
            }
        println("PASS cover decoding, coalescing, viewport cancellation, LRU and epoch isolation")
    }
}
