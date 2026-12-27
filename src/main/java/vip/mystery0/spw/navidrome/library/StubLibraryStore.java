package vip.mystery0.spw.navidrome.library;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import vip.mystery0.spw.navidrome.model.Models.Song;
import vip.mystery0.spw.navidrome.net.Json;
import vip.mystery0.spw.navidrome.net.SubsonicClient;

/** 管理实验性原生音乐库占位文件目录及路径到 Navidrome 歌曲的映射索引。 */
public final class StubLibraryStore {
    private static final String INDEX_FILE = "index.json";
    private static final String TRACKS_DIR = "tracks";
    private static final String PLAYLISTS_DIR = "playlists";
    private static final Pattern PERCENT_ESCAPE = Pattern.compile("%(?=[0-9A-Fa-f]{2})");

    public record Entry(
            String relativePath,
            String songId,
            String coverId,
            String title,
            String artist,
            String album,
            long durationMs,
            String accountIdentity) {
        public Song toSong() {
            return new Song(songId, title, artist, album, durationMs, coverId);
        }
    }

    /** 保留当次导出的绝对路径和顺序，不从共享目录或索引反推歌单。 */
    public record ExportSummary(int totalCount, Path rootDir, Path playlistFile, List<Path> trackFiles) {
        public ExportSummary {
            trackFiles = List.copyOf(trackFiles);
        }

        public int exportedCount() {
            return trackFiles.size();
        }
    }

    private final Path root;
    private final Map<String, Entry> byPath = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    public StubLibraryStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
        loadIndex();
    }

    public Path rootDir() {
        return root;
    }

    public int count() {
        return byPath.size();
    }

    public Entry lookup(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            return byPath.get(normalizeKey(Path.of(path)));
        } catch (Exception e) {
            return null;
        }
    }

    public Entry lookup(File file) {
        if (file == null) {
            return null;
        }
        try {
            return byPath.get(normalizeKey(file.toPath()));
        } catch (Exception e) {
            return null;
        }
    }

    public boolean ownsPath(String path) {
        return lookup(path) != null;
    }

    public boolean ownsFile(File file) {
        return lookup(file) != null;
    }

    /** 导出歌曲列表为极小占位 FLAC 文件；如提供歌单名则同步写出 M3U8 歌单。 */
    public ExportSummary exportSongs(
            List<Song> songs, String accountIdentity, String playlistName) throws IOException {
        if (songs == null || songs.isEmpty()) {
            throw new IllegalArgumentException("没有可导出的歌曲");
        }
        if (accountIdentity == null || accountIdentity.isBlank()) {
            throw new IllegalArgumentException("缺少服务器账户标识");
        }
        synchronized (writeLock) {
            Files.createDirectories(root);
            List<Path> exportedFiles = new ArrayList<>();
            Map<String, Entry> merged = new LinkedHashMap<>();
            for (Entry existing : byPath.values()) {
                merged.put(existing.relativePath(), existing);
            }

            String accountBucket = shortHash(accountIdentity);
            boolean playlist = playlistName != null && !playlistName.isBlank();
            Map<String, Integer> occurrences = new HashMap<>();
            for (Song song : songs) {
                if (song == null || song.id() == null || song.id().isBlank()) {
                    throw new IllegalArgumentException("存在缺少标识的曲目，无法完整导出");
                }
                // SPW 导入时按路径去重。同曲第 n 次出现使用稳定的独立文件，首份沿用原路径。
                int occurrence = playlist ? occurrences.merge(song.id(), 1, Integer::sum) : 1;
                Path relative = relativeTrackPath(accountBucket, song, occurrence);
                Path target = resolveInsideRoot(relative);
                Files.createDirectories(target.getParent());
                byte[] flac = StubFlacWriter.encode(song);
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(target) != flac.length
                        || !Arrays.equals(Files.readAllBytes(target), flac)) {
                    atomicWrite(target, flac);
                }

                String relativePosix = relative.toString().replace('\\', '/');
                Entry entry =
                        new Entry(
                                relativePosix,
                                song.id(),
                                song.coverId(),
                                song.title(),
                                song.artist(),
                                song.album(),
                                song.durationMs(),
                                accountIdentity);
                merged.put(relativePosix, entry);
                byPath.put(normalizeKey(target), entry);
                exportedFiles.add(target);
            }

            Path playlistFile = null;
            if (playlist) {
                playlistFile = writePlaylist(playlistName, exportedFiles, songs);
            }

            saveIndexLocked(new ArrayList<>(merged.values()));
            return new ExportSummary(byPath.size(), root, playlistFile, exportedFiles);
        }
    }

    /** 清空占位目录内由插件生成的所有文件与索引，严格限制在根目录以内。 */
    public void clear() throws IOException {
        synchronized (writeLock) {
            byPath.clear();
            if (!Files.exists(root)) {
                return;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                for (Path p : paths) {
                    Path normalized = p.toAbsolutePath().normalize();
                    if (!normalized.startsWith(root)) {
                        throw new IOException("Refused to delete outside stub library root");
                    }
                    if (!normalized.equals(root)) {
                        Files.deleteIfExists(normalized);
                    }
                }
            }
        }
    }

    private Path writePlaylist(String playlistName, List<Path> files, List<Song> songs)
            throws IOException {
        String safeName = sanitizeSegment(playlistName, "playlist", 48);
        String suffix = shortHash(playlistName);
        Path relative = Path.of(PLAYLISTS_DIR, safeName + "-" + suffix + ".m3u8");
        Path target = resolveInsideRoot(relative);
        Files.createDirectories(target.getParent());

        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < files.size(); i++) {
            Song song = songs.get(i);
            long seconds = Math.max(0L, song.durationMs() / 1000L);
            String label =
                    song.artist().isBlank()
                            ? song.title()
                            : song.artist() + " - " + song.title();
            sb.append("#EXTINF:")
                    .append(seconds)
                    .append(",")
                    .append(label.replace('\r', ' ').replace('\n', ' '))
                    .append('\n');
            sb.append(files.get(i).toAbsolutePath().normalize()).append('\n');
        }
        atomicWrite(target, sb.toString().getBytes(StandardCharsets.UTF_8));
        return target;
    }

    private Path relativeTrackPath(String accountBucket, Song song, int occurrence) {
        String artistDir =
                sanitizeSegment(
                        song.albumArtist().isBlank() ? song.artist() : song.albumArtist(),
                        "Unknown Artist",
                        40);
        String albumDir = sanitizeSegment(song.album(), "Unknown Album", 40);
        String prefix = "";
        if (song.discNumber() > 0 && song.trackNumber() > 0) {
            prefix = String.format(Locale.ROOT, "%d-%02d ", song.discNumber(), song.trackNumber());
        } else if (song.trackNumber() > 0) {
            prefix = String.format(Locale.ROOT, "%02d ", song.trackNumber());
        }
        String titlePart = sanitizeSegment(song.title(), "Track", 48);
        String hash = shortHash(song.id());
        String suffix = occurrence == 1 ? "" : "-" + occurrence;
        String fileName = prefix + titlePart + " [" + hash + "]" + suffix + ".flac";
        return Path.of(TRACKS_DIR, accountBucket, artistDir, albumDir, fileName);
    }

    private Path resolveInsideRoot(Path relative) throws IOException {
        Path resolved = root.resolve(relative).toAbsolutePath().normalize();
        if (!resolved.startsWith(root)) {
            throw new IOException("Path escapes stub library root: " + relative);
        }
        return resolved;
    }

    private void loadIndex() {
        Path index = root.resolve(INDEX_FILE);
        if (!Files.isRegularFile(index)) {
            return;
        }
        try {
            String content = Files.readString(index, StandardCharsets.UTF_8);
            Map<String, Object> parsed = Json.object(Json.parse(content));
            List<Map<String, Object>> items = Json.objects(parsed.get("entries"));
            for (Map<String, Object> item : items) {
                String rel = Json.str(item, "relativePath");
                String songId = Json.str(item, "songId");
                String accountIdentity = Json.str(item, "accountIdentity");
                if (rel.isBlank() || songId.isBlank() || accountIdentity.isBlank()) {
                    continue;
                }
                Path resolved = resolveInsideRoot(Path.of(rel));
                if (!Files.isRegularFile(resolved)) {
                    continue;
                }
                Entry entry =
                        new Entry(
                                rel,
                                songId,
                                Json.str(item, "coverId"),
                                Json.str(item, "title"),
                                Json.str(item, "artist"),
                                Json.str(item, "album"),
                                Math.max(0L, Json.number(item, "durationMs")),
                                accountIdentity);
                byPath.put(normalizeKey(resolved), entry);
            }
        } catch (Exception e) {
            System.err.println(
                    "[SPW Navidrome] Failed to restore stub library index: "
                            + e.getClass().getSimpleName());
        }
    }

    private void saveIndexLocked(List<Entry> entries) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"version\": 1,\n  \"entries\": [\n");
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            sb.append("    {");
            sb.append("\"relativePath\":").append(jsonString(e.relativePath())).append(",");
            sb.append("\"songId\":").append(jsonString(e.songId())).append(",");
            sb.append("\"coverId\":").append(jsonString(e.coverId())).append(",");
            sb.append("\"title\":").append(jsonString(e.title())).append(",");
            sb.append("\"artist\":").append(jsonString(e.artist())).append(",");
            sb.append("\"album\":").append(jsonString(e.album())).append(",");
            sb.append("\"durationMs\":").append(e.durationMs()).append(",");
            sb.append("\"accountIdentity\":").append(jsonString(e.accountIdentity()));
            sb.append("}");
            if (i + 1 < entries.size()) {
                sb.append(",");
            }
            sb.append("\n");
        }
        sb.append("  ]\n}\n");
        atomicWrite(
                resolveInsideRoot(Path.of(INDEX_FILE)),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(
                        tmp,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String normalizeKey(Path path) {
        return path.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
    }

    private static String shortHash(String text) {
        return SubsonicClient.hash(text).substring(0, 8);
    }

    private static String sanitizeSegment(String raw, String fallback, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || "<>:\"/\\|?*".indexOf(c) >= 0) {
                out.append('_');
            } else {
                out.append(c);
            }
        }
        String cleaned = out.toString().trim();
        while (cleaned.endsWith(".") || cleaned.endsWith(" ")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) {
            return fallback;
        }
        if (cleaned.length() > maxLen) {
            cleaned = cleaned.substring(0, maxLen).trim();
        }
        // 避开 Windows 保留设备名
        String upper = cleaned.toUpperCase(Locale.ROOT);
        if (upper.equals("CON")
                || upper.equals("PRN")
                || upper.equals("AUX")
                || upper.equals("NUL")
                || upper.matches("COM[1-9]|LPT[1-9]")) {
            return "_" + cleaned;
        }
        // SPW 1.20.0 导入时会把本地路径中的 %xx 当成转义符。只修改文件名，保留标签原文。
        return PERCENT_ESCAPE.matcher(cleaned).replaceAll("％");
    }

    private static String jsonString(String value) {
        if (value == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
