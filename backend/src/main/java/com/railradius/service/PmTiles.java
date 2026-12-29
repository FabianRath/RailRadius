package com.railradius.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;

/**
 * The index of a PMTiles v3 archive (#173, https://github.com/protomaps/PMTiles/blob/main/spec/v3/spec.md): its
 * header and every tile entry of its directories, flattened into one list in the file's order, which the spec makes
 * ascending by tile ID. The tile bytes stay in the file and are read per tile.
 *
 * @param header      the file's first {@value HEADER_BYTES} bytes, to tell whether the file was replaced
 * @param boundsDeg   west, south, east, north
 * @param tileIds     the entries' tile IDs, for the binary search; the other arrays hold the rest of each entry, as
 *                    columns: the server keeps the index of a world file, a third of a million entries, as long as it
 *                    runs
 */
record PmTiles(byte[] header, int minZoom, int maxZoom, List<Double> boundsDeg,
               long tileDataOffset, long[] tileIds, long[] offsets, int[] lengths, long[] runLengths) {

    static final int HEADER_BYTES = 127;
    // Where the header holds the offset and length of the root directory, then of the metadata, the leaf directories
    // and the tiles, then the counts of tiles, entries and tile contents
    static final int ROOT_OFFSET = 8;
    static final int METADATA_OFFSET = 24;
    private static final int ROOT_LENGTH = 16;
    private static final int LEAF_DIRS_OFFSET = 40;
    private static final int TILE_DATA_OFFSET = 56;
    private static final int DIRECTORY_COMPRESSION = 97;
    private static final int TILE_COMPRESSION = 98;
    private static final int MIN_ZOOM_BYTE = 100;
    private static final int MAX_ZOOM_BYTE = 101;
    private static final int BOUNDS = 102; // west, south, east, north, 4 bytes each
    private static final byte[] MAGIC = {'P', 'M', 'T', 'i', 'l', 'e', 's', 3};
    private static final int COMPRESSION_NONE = 1;
    private static final int COMPRESSION_GZIP = 2;
    private static final double E7 = 1e7;
    // A tile ID must fit a long; deeper zooms do not occur in web maps
    private static final int MAX_ZOOM = 26;

    /** Reads the header and every directory; IOException when the file is no PMTiles v3 archive this can read. */
    static PmTiles read(FileChannel channel) throws IOException {
        byte[] header = readHeader(channel);
        if (!Arrays.equals(header, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
            throw new IOException("Not a PMTiles v3 file");
        }
        ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        boolean internalGzipped = isDirectoryGzipped(h.get(DIRECTORY_COMPRESSION));
        // Served as stored, with Content-Encoding: gzip; scripts/rail-tiles.sh writes no other
        byte tileCompression = h.get(TILE_COMPRESSION);
        if (tileCompression != COMPRESSION_GZIP) {
            throw new IOException("Unsupported tile compression " + tileCompression);
        }
        List<Entry> entries = new ArrayList<>();
        readDirectory(channel, internalGzipped, h.getLong(ROOT_OFFSET), h.getLong(ROOT_LENGTH),
                h.getLong(LEAF_DIRS_OFFSET), entries);
        List<Double> bounds = IntStream.range(0, 4).mapToObj(i -> h.getInt(BOUNDS + i * Integer.BYTES) / E7).toList();
        return new PmTiles(header, h.get(MIN_ZOOM_BYTE), h.get(MAX_ZOOM_BYTE), bounds, h.getLong(TILE_DATA_OFFSET),
                entries.stream().mapToLong(Entry::tileId).toArray(),
                entries.stream().mapToLong(Entry::offset).toArray(),
                entries.stream().mapToInt(Entry::length).toArray(),
                entries.stream().mapToLong(Entry::runLength).toArray());
    }

    int entryCount() {
        return tileIds.length;
    }

    Entry entry(int i) {
        return new Entry(tileIds[i], offsets[i], lengths[i], runLengths[i]);
    }

    /** Every entry, in the file's order. */
    List<Entry> entries() {
        return IntStream.range(0, entryCount()).mapToObj(this::entry).toList();
    }

    static byte[] readHeader(FileChannel channel) throws IOException {
        return readBytes(channel, 0, HEADER_BYTES);
    }

    /** The tile's bytes as stored, gzipped; empty where the archive has none. */
    Optional<byte[]> tile(FileChannel channel, int zoom, int x, int y) throws IOException {
        if (zoom < 0 || zoom > Math.min(maxZoom, MAX_ZOOM) || x < 0 || y < 0 || x >= 1 << zoom || y >= 1 << zoom) {
            return Optional.empty();
        }
        long tileId = tileId(zoom, x, y);
        int i = Arrays.binarySearch(tileIds, tileId);
        // Not an entry's first tile: the entry before may cover it by its run length
        if (i < 0) i = -i - 2;
        if (i < 0) return Optional.empty();
        Entry entry = entry(i);
        if (tileId >= entry.tileId() + entry.runLength()) return Optional.empty();
        return Optional.of(bytes(channel, entry));
    }

    /** The bytes of the entry's tiles as stored. */
    byte[] bytes(FileChannel channel, Entry entry) throws IOException {
        return readBytes(channel, tileDataOffset + entry.offset(), entry.length());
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

    /** Adds the directory's tile entries and, depth first, those of the leaf directories it points to. */
    private static void readDirectory(FileChannel channel, boolean gzipped, long offset, long length,
                                      long leafDirsOffset, List<Entry> into) throws IOException {
        byte[] bytes = readBytes(channel, offset, Math.toIntExact(length));
        ProtobufCursor dir = new ProtobufCursor(gzipped ? gunzip(bytes, 0, bytes.length) : bytes);
        int count = Math.toIntExact(dir.varint());
        long[] ids = new long[count];
        long[] offsets = new long[count];
        long[] lengths = new long[count];
        long[] runs = new long[count];
        long id = 0;
        for (int i = 0; i < count; i++) ids[i] = id += dir.varint();
        for (int i = 0; i < count; i++) runs[i] = dir.varint();
        for (int i = 0; i < count; i++) lengths[i] = dir.varint();
        for (int i = 0; i < count; i++) {
            long value = dir.varint();
            // 0 means right after the previous entry
            offsets[i] = value == 0 && i > 0 ? offsets[i - 1] + lengths[i - 1] : value - 1;
        }
        for (int i = 0; i < count; i++) {
            if (runs[i] == 0) {
                readDirectory(channel, gzipped, leafDirsOffset + offsets[i], lengths[i], leafDirsOffset, into);
            } else {
                into.add(new Entry(ids[i], offsets[i], Math.toIntExact(lengths[i]), runs[i]));
            }
        }
    }

    static byte[] gunzip(byte[] bytes, int from, int length) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes, from, length))) {
            return in.readAllBytes();
        }
    }

    private static byte[] readBytes(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new IOException("PMTiles file ends before byte " + (position + length));
            }
        }
        return buffer.array();
    }

    /** Tiles tileId to tileId + runLength - 1 (the same bytes), at offset in the tile data. */
    record Entry(long tileId, long offset, int length, long runLength) {
    }
}
