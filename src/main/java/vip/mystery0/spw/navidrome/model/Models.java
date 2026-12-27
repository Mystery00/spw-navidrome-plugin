package vip.mystery0.spw.navidrome.model;

import vip.mystery0.spw.navidrome.net.Json;
import java.util.List;
import java.util.Map;

public final class Models {
    private Models() {}

    public record Song(
            String id,
            String title,
            String artist,
            String album,
            long durationMs,
            String coverId,
            String albumArtist,
            int trackNumber,
            int discNumber,
            int year,
            String genre,
            int sampleRate,
            int bitDepth) {
        public Song(
                String id,
                String title,
                String artist,
                String album,
                long durationMs,
                String coverId) {
            this(id, title, artist, album, durationMs, coverId, "", 0, 0, 0, "", 0, 0);
        }

        public static Song from(Map<String, Object> m) {
            String id = Json.str(m, "id");
            if (id.isBlank()) {
                throw new IllegalArgumentException("Missing song ID");
            }
            long seconds = Json.number(m, "duration");
            String albumArtist = Json.str(m, "albumArtist");
            if (albumArtist.isBlank()) {
                albumArtist = Json.str(m, "displayAlbumArtist");
            }
            return new Song(
                    id,
                    Json.str(m, "title"),
                    Json.str(m, "artist"),
                    Json.str(m, "album"),
                    Math.multiplyExact(Math.max(0, seconds), 1000),
                    Json.str(m, "coverArt"),
                    albumArtist,
                    boundedInt(Json.number(m, "track")),
                    boundedInt(Json.number(m, "discNumber")),
                    boundedInt(Json.number(m, "year")),
                    Json.str(m, "genre"),
                    boundedInt(Json.number(m, "samplingRate")),
                    boundedInt(Json.number(m, "bitDepth")));
        }

        private static int boundedInt(long value) {
            if (value <= 0) {
                return 0;
            }
            return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
        }
    }

    public record Collection(String id, String name, String artist, long count, String coverId) {
        public static Collection from(Map<String, Object> m) {
            String artist = Json.str(m, "artist");
            return new Collection(
                    Json.str(m, "id"),
                    Json.str(m, "name"),
                    artist.isBlank() ? Json.str(m, "owner") : artist,
                    Json.number(m, "songCount"),
                    Json.str(m, "coverArt"));
        }

        @Override
        public String toString() {
            return name + (artist.isBlank() ? "" : " — " + artist) + "（" + count + " 首）";
        }
    }

    public record Artist(String id, String name, long albumCount, String coverId) {
        public static Artist from(Map<String, Object> m) {
            return new Artist(
                    Json.str(m, "id"),
                    Json.str(m, "name"),
                    Json.number(m, "albumCount"),
                    Json.str(m, "coverArt"));
        }
    }

    public record SearchResult(List<Collection> albums, List<Song> songs) {
        public SearchResult {
            albums = List.copyOf(albums);
            songs = List.copyOf(songs);
        }
    }

    public record StarredResult(List<Collection> albums, List<Song> songs) {
        public StarredResult {
            albums = List.copyOf(albums);
            songs = List.copyOf(songs);
        }
    }

    public enum AlbumOrder {
        NEWEST("newest"),
        RECENT("recent"),
        FREQUENT("frequent"),
        ALPHABETICAL_BY_NAME("alphabeticalByName"),
        RANDOM("random");

        private final String type;

        AlbumOrder(String type) {
            this.type = type;
        }

        public String type() {
            return type;
        }
    }
}
