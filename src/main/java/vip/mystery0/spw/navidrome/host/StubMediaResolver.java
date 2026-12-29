package vip.mystery0.spw.navidrome.host;

import java.io.File;
import java.io.IOException;

/** 将 SPW 原生曲库中的占位文件路径解析回当前会话的 Navidrome 流、封面与歌词。 */
public interface StubMediaResolver {
    enum CoverKind {
        UNHANDLED,
        NO_COVER,
        BYTES
    }

    record CoverResult(CoverKind kind, byte[] bytes) {
        public static final CoverResult UNHANDLED = new CoverResult(CoverKind.UNHANDLED, null);
        public static final CoverResult NO_COVER = new CoverResult(CoverKind.NO_COVER, null);

        public static CoverResult ofBytes(byte[] bytes) {
            if (bytes == null || bytes.length == 0) {
                return NO_COVER;
            }
            return new CoverResult(CoverKind.BYTES, bytes);
        }
    }

    /** 只读内存索引，供宿主在恢复连接之前决定是否保护占位曲目。 */
    default boolean hasStubs() {
        return false;
    }

    boolean ownsPath(String path);

    boolean ownsFile(File file);

    /** 仅允许匹配的活动账户使用占位封面缓存，判断时不访问网络。 */
    default boolean hasActiveCover(File file) {
        return false;
    }

    /** 命中占位路径且当前已连接匹配账户时返回本地回环流 URL，否则返回 null。 */
    String resolveStreamUrl(String path);

    /** 命中占位路径时解析封面；未连接或临时失败抛出 IOException 以避免写入宿主无封面负缓存。 */
    CoverResult resolveCover(File file) throws IOException;

    /** 命中占位路径且当前已连接匹配账户时返回歌词文本，否则返回 null。 */
    String resolveLyrics(String path);
}
