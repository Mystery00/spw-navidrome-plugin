package vip.mystery0.spw.navidrome.library;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import vip.mystery0.spw.navidrome.model.Models.Song;

/** 生成供 SPW 原生音乐库扫描的极小合法占位 FLAC 文件（仅含元数据与一帧静音音频）。 */
public final class StubFlacWriter {
    private static final int DEFAULT_SAMPLE_RATE = 44100;
    private static final int DEFAULT_CHANNELS = 2;
    private static final int DEFAULT_BITS_PER_SAMPLE = 16;
    private static final int MIN_FRAME_SAMPLES = 192;
    private static final long MAX_TOTAL_SAMPLES = 0xFFFFFFFFFL;

    private StubFlacWriter() {}

    public static byte[] encode(Song song) throws IOException {
        if (song == null || song.id().isBlank()) {
            throw new IllegalArgumentException("Song ID is required");
        }
        int sampleRate = validSampleRate(song.sampleRate());
        int bitsPerSample = validBitsPerSample(song.bitDepth());
        long totalSamples = computeTotalSamples(song.durationMs(), sampleRate);

        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        out.write("fLaC".getBytes(StandardCharsets.US_ASCII));

        byte[] streamInfo = buildStreamInfo(sampleRate, DEFAULT_CHANNELS, bitsPerSample, totalSamples);
        writeMetadataBlock(out, 0, false, streamInfo);

        Map<String, String> tags = buildTags(song);
        byte[] vorbisComment = buildVorbisComment(tags);
        writeMetadataBlock(out, 4, true, vorbisComment);

        out.write(buildMinimalSilenceFrame(DEFAULT_CHANNELS, bitsPerSample));
        return out.toByteArray();
    }

    private static int validSampleRate(int raw) {
        if (raw >= 8000 && raw <= 655350) {
            return raw;
        }
        return DEFAULT_SAMPLE_RATE;
    }

    private static int validBitsPerSample(int raw) {
        if (raw >= 8 && raw <= 32) {
            return raw;
        }
        return DEFAULT_BITS_PER_SAMPLE;
    }

    private static long computeTotalSamples(long durationMs, int sampleRate) {
        if (durationMs <= 0) {
            return MIN_FRAME_SAMPLES;
        }
        long samples = (durationMs * (long) sampleRate) / 1000L;
        if (samples < MIN_FRAME_SAMPLES) {
            return MIN_FRAME_SAMPLES;
        }
        return Math.min(samples, MAX_TOTAL_SAMPLES);
    }

    private static Map<String, String> buildTags(Song song) {
        Map<String, String> tags = new LinkedHashMap<>();
        putIfNotBlank(tags, "TITLE", song.title());
        putIfNotBlank(tags, "ARTIST", song.artist());
        putIfNotBlank(tags, "ALBUM", song.album());
        String albumArtist = song.albumArtist().isBlank() ? song.artist() : song.albumArtist();
        putIfNotBlank(tags, "ALBUMARTIST", albumArtist);
        if (song.trackNumber() > 0) {
            tags.put("TRACKNUMBER", Integer.toString(song.trackNumber()));
        }
        if (song.discNumber() > 0) {
            tags.put("DISCNUMBER", Integer.toString(song.discNumber()));
        }
        if (song.year() > 0) {
            tags.put("DATE", Integer.toString(song.year()));
        }
        putIfNotBlank(tags, "GENRE", song.genre());
        tags.put("SPW_NAVIDROME_SONG_ID", song.id());
        putIfNotBlank(tags, "SPW_NAVIDROME_COVER_ID", song.coverId());
        return tags;
    }

    private static void putIfNotBlank(Map<String, String> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private static byte[] buildStreamInfo(
            int sampleRate, int channels, int bitsPerSample, long totalSamples) {
        byte[] info = new byte[34];
        // minBlockSize = 192, maxBlockSize = 4096
        info[0] = 0x00;
        info[1] = (byte) 0xC0;
        info[2] = 0x10;
        info[3] = 0x00;
        long packed =
                ((long) (sampleRate & 0xFFFFF) << 44)
                        | ((long) ((channels - 1) & 0x7) << 41)
                        | ((long) ((bitsPerSample - 1) & 0x1F) << 36)
                        | (totalSamples & MAX_TOTAL_SAMPLES);
        for (int i = 0; i < 8; i++) {
            info[10 + i] = (byte) ((packed >>> (56 - i * 8)) & 0xFF);
        }
        return info;
    }

    private static void writeMetadataBlock(
            ByteArrayOutputStream out, int type, boolean isLast, byte[] payload) {
        int header = (isLast ? 0x80 : 0x00) | (type & 0x7F);
        out.write(header);
        int length = payload.length;
        out.write((length >>> 16) & 0xFF);
        out.write((length >>> 8) & 0xFF);
        out.write(length & 0xFF);
        out.write(payload, 0, length);
    }

    private static byte[] buildVorbisComment(Map<String, String> tags) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] vendor = "spw-navidrome-stub".getBytes(StandardCharsets.UTF_8);
        writeLeInt(out, vendor.length);
        out.write(vendor);
        writeLeInt(out, tags.size());
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            byte[] pair =
                    (entry.getKey() + "=" + entry.getValue()).getBytes(StandardCharsets.UTF_8);
            writeLeInt(out, pair.length);
            out.write(pair);
        }
        return out.toByteArray();
    }

    private static byte[] buildMinimalSilenceFrame(int channels, int bitsPerSample) {
        // 合法常量静音帧：blocksize=192(0x1)，采样率与位深沿用 STREAMINFO(0x0)，帧序号=0
        byte[] header = new byte[5];
        header[0] = (byte) 0xFF;
        header[1] = (byte) 0xF8;
        header[2] = 0x10;
        header[3] = (byte) (((channels - 1) << 4) & 0xF0);
        header[4] = 0x00;
        byte crc8 = crc8(header);

        int bitsPerSubframe = 8 + bitsPerSample;
        int subframeBytes = (bitsPerSubframe * channels + 7) / 8;

        ByteArrayOutputStream frame = new ByteArrayOutputStream(6 + subframeBytes + 2);
        frame.write(header, 0, header.length);
        frame.write(crc8);
        frame.write(new byte[subframeBytes], 0, subframeBytes);

        int crc16 = crc16(frame.toByteArray());
        frame.write((crc16 >>> 8) & 0xFF);
        frame.write(crc16 & 0xFF);
        return frame.toByteArray();
    }

    private static byte crc8(byte[] data) {
        int crc = 0;
        for (byte b : data) {
            crc ^= (b & 0xFF);
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x80) != 0) {
                    crc = (crc << 1) ^ 0x07;
                } else {
                    crc <<= 1;
                }
                crc &= 0xFF;
            }
        }
        return (byte) crc;
    }

    private static int crc16(byte[] data) {
        int crc = 0;
        for (byte b : data) {
            crc ^= ((b & 0xFF) << 8);
            for (int i = 0; i < 16; i++) {
                if ((crc & 0x8000) != 0) {
                    crc = (crc << 1) ^ 0x8005;
                } else {
                    crc <<= 1;
                }
                crc &= 0xFFFF;
            }
        }
        return crc;
    }

    private static void writeLeInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }
}
