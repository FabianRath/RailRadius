package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;

/**
 * A PMTiles v3 archive (#173, https://github.com/protomaps/PMTiles/blob/main/spec/v3/spec.md): its header and root
 * directory, and the leaf directories as they are asked for, of which the last used stay in a bounded cache (#482: the
 * world's base map has some 25 million entries, too many to hold). The tile bytes stay in the file and are read per
 * tile. Every read goes through a {@link Source} of the same bytes, which the caller opens.
 */
final class PmTiles {

    static final int HEADER_BYTES = 127;
    // Where the header holds the offset and length of the root directory, then of the metadata, the leaf directories
    // and the tiles, then the counts of tiles, entries and tile contents
    static final int ROOT_OFFSET = 8;
    static final int METADATA_OFFSET = 24;
    private static final int ROOT_LENGTH = 16;
    private static final int METADATA_LENGTH = 32;
    private static final int LEAF_DIRS_OFFSET = 40;
    private static final int LEAF_DIRS_LENGTH = 48;
    private static final int TILE_DATA_OFFSET = 56;
    private static final int ENTRY_COUNT = 80;
    private static final int DIRECTORY_COMPRESSION = 97;
    private static final int TILE_COMPRESSION = 98;
    private static final int MIN_ZOOM_BYTE = 100;
    private static final int MAX_ZOOM_BYTE = 101;
    private static final int BOUNDS = 102; // west, south, east, north, 4 bytes each
    private static final byte[] MAGIC = {'P', 'M', 'T', 'i', 'l', 'e', 's', 3};
    private static final int COMPRESSION_NONE = 1;
    private static final int COMPRESSION_GZIP = 2;
    private static final int COMPRESSION_BROTLI = 3;
    private static final double E7 = 1e7;
    // A tile ID must fit a long; deeper zooms do not occur in web maps
    private static final int MAX_ZOOM = 26;
    // The spec has a root and one level of leaf directories; a file that points deeper is damaged, or points in a circle
    private static final int MAX_DIRECTORY_DEPTH = 4;
    // Entries of leaf directories kept per archive, 24 bytes each: 12 MB, which is every entry of the rail tiles and
    // some 60 leaf directories of the world's base map
    private static final int CACHED_LEAF_ENTRIES = 500_000;
    private static final int HASH_BUFFER_BYTES = 1 << 16;
    private static final int VERSION_BYTES = 8;

    private final byte[] header;
    private final ByteBuffer fields;
    private final boolean directoriesGzipped;
    private final String contentEncoding;
    private final Directory root;
    private final Cache<Long, Directory> leaves = Caffeine.newBuilder()
            .maximumWeight(CACHED_LEAF_ENTRIES)
            .weigher((Long offset, Directory leaf) -> leaf.size())
            .build();

    private PmTiles(Source source, byte[] header) throws IOException {
        if (!Arrays.equals(header, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
            throw new IOException("Not a PMTiles v3 file");
        }
        this.header = header;
        this.fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        this.directoriesGzipped = isDirectoryGzipped(fields.get(DIRECTORY_COMPRESSION));
        this.contentEncoding = encodingOfTiles(fields.get(TILE_COMPRESSION));
        this.root = directory(source, fields.getLong(ROOT_OFFSET), fields.getLong(ROOT_LENGTH));
    }

    /** Reads the header and the root directory; IOException when this is no PMTiles v3 archive this can read. */
    static PmTiles read(Source source) throws IOException {
        return new PmTiles(source, readHeader(source));
    }

    static byte[] readHeader(Source source) throws IOException {
        return source.read(0, HEADER_BYTES);
    }

    /** The file's first {@value HEADER_BYTES} bytes, to tell whether the file was replaced. */
    byte[] header() {
        return header;
    }

    int minZoom() {
        return fields.get(MIN_ZOOM_BYTE);
    }

    int maxZoom() {
        return fields.get(MAX_ZOOM_BYTE);
    }

    /** West, south, east, north. */
    List<Double> boundsDeg() {
        return IntStream.range(0, 4).mapToObj(i -> fields.getInt(BOUNDS + i * Integer.BYTES) / E7).toList();
    }

    /** How the tiles are stored, by the name a Content-Encoding header has for it. */
    String contentEncoding() {
        return contentEncoding;
    }

    /** As the header counts them; 0 where its writer did not. */
    long entryCount() {
        return fields.getLong(ENTRY_COUNT);
    }

    /**
     * Names this build: a hash of the header, of every directory, so of each tile's ID and length, and of the metadata.
     * Browsers keep a tile under it for a year, so another build must get another version, and the same file uploaded
     * again the same. Reads all leaf directories once, in pieces.
     */
    String version(Source source) throws IOException {
        MessageDigest digest = sha256();
        digest.update(header);
        hash(source, digest, fields.getLong(ROOT_OFFSET), fields.getLong(ROOT_LENGTH));
        hash(source, digest, fields.getLong(LEAF_DIRS_OFFSET), fields.getLong(LEAF_DIRS_LENGTH));
        hash(source, digest, fields.getLong(METADATA_OFFSET), fields.getLong(METADATA_LENGTH));
        return HexFormat.of().formatHex(digest.digest(), 0, VERSION_BYTES);
    }

    /** Whether the tile lies in the zooms the archive covers, and in the grid of its zoom. */
    boolean covers(int zoom, int x, int y) {
        return zoom >= minZoom() && zoom <= Math.min(maxZoom(), MAX_ZOOM)
                && x >= 0 && y >= 0 && x < 1 << zoom && y < 1 << zoom;
    }

    /** The tile's bytes as stored; empty where the archive has none. */
    Optional<byte[]> tile(Source source, int zoom, int x, int y) throws IOException {
        if (!covers(zoom, x, y)) return Optional.empty();
        long tileId = tileId(zoom, x, y);
        Directory directory = root;
        for (int depth = 0; depth < MAX_DIRECTORY_DEPTH; depth++) {
            int i = directory.entryAt(tileId);
            if (i < 0) return Optional.empty();
            Entry entry = directory.entry(i);
            if (!entry.isLeafDirectory()) {
                if (tileId >= entry.tileId() + entry.runLength()) return Optional.empty();
                return Optional.of(bytes(source, entry));
            }
            directory = leaf(source, entry);
        }
        throw new IOException("PMTiles directories nested deeper than " + MAX_DIRECTORY_DEPTH);
    }

    /** The bytes of the entry's tiles as stored. */
    byte[] bytes(Source source, Entry entry) throws IOException {
        return source.read(fields.getLong(TILE_DATA_OFFSET) + entry.offset(), entry.length());
    }

    /** Every tile entry, in the file's order: the whole index at once, for builds only. */
    List<Entry> entries(Source source) throws IOException {
        List<Entry> into = new ArrayList<>();
        addEntries(source, root, 1, into);
        return into;
    }

    /** The tile's position on the Hilbert curve of its zoom, after all tiles of the lower zooms (spec, "Tile IDs"). */
    static long tileId(int zoom, int x, int y) {
        long id = ((1L << 2 * zoom) - 1) / 3;
        long hx = x;
        long hy = y;
        for (long s = 1L << zoom - 1; s > 0; s >>= 1) {
            int rx = (hx & s) > 0 ? 1 : 0;
            int ry = (hy & s) > 0 ? 1 : 0;
            id += s * s * ((3 * rx) ^ ry);
            if (ry == 0) {
                if (rx == 1) {
                    hx = s - 1 - hx;
                    hy = s - 1 - hy;
                }
                long swap = hx;
                hx = hy;
                hy = swap;
            }
        }
        return id;
    }

    private static boolean isDirectoryGzipped(byte compression) throws IOException {
        if (compression == COMPRESSION_GZIP) return true;
        if (compression == COMPRESSION_NONE) return false;
        throw new IOException("Unsupported directory compression " + compression);
    }

    // Served as stored: scripts/rail-tiles.sh writes gzip, the base map's tiles are in Brotli (#482)
    private static String encodingOfTiles(byte compression) throws IOException {
        if (compression == COMPRESSION_GZIP) return "gzip";
        if (compression == COMPRESSION_BROTLI) return "br";
        throw new IOException("Unsupported tile compression " + compression);
    }

    private Directory leaf(Source source, Entry pointer) throws IOException {
        try {
            return leaves.get(pointer.offset(), offset -> {
                try {
                    return directory(source, fields.getLong(LEAF_DIRS_OFFSET) + offset, pointer.length());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private Directory directory(Source source, long offset, long length) throws IOException {
        byte[] bytes = source.read(offset, Math.toIntExact(length));
        ProtobufCursor dir = new ProtobufCursor(directoriesGzipped ? gunzip(bytes, 0, bytes.length) : bytes);
        int count = Math.toIntExact(dir.varint());
        long[] ids = new long[count];
        long[] offsets = new long[count];
        int[] lengths = new int[count];
        long[] runs = new long[count];
        long id = 0;
        for (int i = 0; i < count; i++) ids[i] = id += dir.varint();
        for (int i = 0; i < count; i++) runs[i] = dir.varint();
        for (int i = 0; i < count; i++) lengths[i] = Math.toIntExact(dir.varint());
        for (int i = 0; i < count; i++) {
            long value = dir.varint();
            // 0 means right after the previous entry
            offsets[i] = value == 0 && i > 0 ? offsets[i - 1] + lengths[i - 1] : value - 1;
        }
        return new Directory(ids, offsets, lengths, runs);
    }

    private void addEntries(Source source, Directory directory, int depth, List<Entry> into) throws IOException {
        if (depth > MAX_DIRECTORY_DEPTH) {
            throw new IOException("PMTiles directories nested deeper than " + MAX_DIRECTORY_DEPTH);
        }
        for (int i = 0; i < directory.size(); i++) {
            Entry entry = directory.entry(i);
            if (entry.isLeafDirectory()) {
                Directory leaf = directory(source, fields.getLong(LEAF_DIRS_OFFSET) + entry.offset(), entry.length());
                addEntries(source, leaf, depth + 1, into);
            } else {
                into.add(entry);
            }
        }
    }

    private static void hash(Source source, MessageDigest digest, long offset, long length) throws IOException {
        for (long done = 0; done < length; done += HASH_BUFFER_BYTES) {
            digest.update(source.read(offset + done, (int) Math.min(HASH_BUFFER_BYTES, length - done)));
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("No SHA-256", e);
        }
    }

    static byte[] gunzip(byte[] bytes, int from, int length) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes, from, length))) {
            return in.readAllBytes();
        }
    }

    /** The archive's bytes: an open file, or a file held in memory. */
    interface Source extends Closeable {

        /** IOException when the archive ends before position + length. */
        byte[] read(long position, int length) throws IOException;

        @Override
        default void close() throws IOException {
        }

        /** Closes the channel with the source. */
        static Source of(FileChannel channel) {
            return new Source() {
                @Override
                public byte[] read(long position, int length) throws IOException {
                    ByteBuffer buffer = ByteBuffer.allocate(length);
                    while (buffer.hasRemaining()) {
                        if (channel.read(buffer, position + buffer.position()) < 0) throw endsBefore(position + length);
                    }
                    return buffer.array();
                }

                @Override
                public void close() throws IOException {
                    channel.close();
                }
            };
        }

        static Source of(byte[] file) {
            return (position, length) -> {
                if (position < 0 || position + length > file.length) throw endsBefore(position + length);
                return Arrays.copyOfRange(file, (int) position, (int) position + length);
            };
        }

        private static IOException endsBefore(long end) {
            return new IOException("PMTiles file ends before byte " + end);
        }
    }

    /**
     * Tiles tileId to tileId + runLength - 1 (the same bytes), at offset in the tile data; with a run length of 0, the
     * leaf directory at offset in the leaf directories, for the tiles from tileId on.
     */
    record Entry(long tileId, long offset, int length, long runLength) {

        boolean isLeafDirectory() {
            return runLength == 0;
        }
    }

    /** A directory's entries as columns, ascending by tile ID. */
    private record Directory(long[] tileIds, long[] offsets, int[] lengths, long[] runLengths) {

        int size() {
            return tileIds.length;
        }

        Entry entry(int i) {
            return new Entry(tileIds[i], offsets[i], lengths[i], runLengths[i]);
        }

        /** The last entry that starts at or before the tile, which alone can cover it; -1 when all start after it. */
        int entryAt(long tileId) {
            int i = Arrays.binarySearch(tileIds, tileId);
            return i >= 0 ? i : -i - 2;
        }
    }
}
