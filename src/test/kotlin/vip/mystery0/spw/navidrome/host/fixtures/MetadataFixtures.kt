package vip.mystery0.spw.navidrome.host.fixtures

/** 编译后由测试工具改写 JVM 名称，Metadata 保留原始语义。 */
class MetadataColors(
    val highlight: Long,
    val text: Long,
    val subText: Long,
    val background: Long,
    val surface: Long,
    val alternate: Long,
    val border: Long,
    val onHighlight: Long,
    val success: Long,
    val warning: Long,
    val error: Long,
)

/** 两个同类型属性不能仅凭字段类型或反射枚举顺序区分。 */
class MetadataDynamicColors(val light: MetadataColors, val dark: MetadataColors)

/** 与目标签名不同的干扰类型，不得被颜色解析器误认领。 */
class MetadataDistractor(val highlight: String, val text: Long)

/** 模拟本机播放状态，夹具中的 JVM 方法名均会被改写。 */
abstract class LocalPlayer {
    private val lastReportedIsPlaying = java.util.concurrent.atomic.AtomicBoolean()

    abstract fun getIsPlaying(): Boolean

    abstract fun canPlay(index: Int): Boolean

    fun isIdle(): Boolean = false

    fun update(state: ActivityState) {
        if (state == ActivityState.Ready) lastReportedIsPlaying.set(getIsPlaying())
    }
}

enum class ActivityState {
    Ready,
    Idle,
}

abstract class MissingActivity {
    abstract fun isDeviceLost(): Boolean
}

abstract class AmbiguousActivity {
    private val lastReportedIsPlaying = java.util.concurrent.atomic.AtomicBoolean()

    abstract fun getIsPlaying(): Boolean

    abstract fun isDeviceLost(): Boolean
}

/** 同一语义仍在 Metadata 中，但留下的唯一抽象 getter 并非被采样的成员。 */
abstract class UnrelatedActivity {
    private val lastReportedIsPlaying = java.util.concurrent.atomic.AtomicBoolean()

    fun getIsPlaying(): Boolean = false

    abstract fun isDeviceLost(): Boolean

    fun update(state: ActivityState) {
        if (state == ActivityState.Ready) lastReportedIsPlaying.set(getIsPlaying())
    }
}
