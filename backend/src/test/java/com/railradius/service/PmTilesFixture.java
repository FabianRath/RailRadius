package com.railradius.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/**
 * Writes small PMTiles v3 files as Planetiler does: gzipped directories, the tiles in tile ID order. With leaf, the
 * root directory points to one leaf directory holding the entries; with entriesPerLeaf, to as many as that takes.
 */
public final class PmTilesFixture {

    /** Tiles tileId to tileId + runLength - 1, all with these (already compressed) bytes. */
    public record Tile(long tileId, int runLength, byte[] bytes) {
    }

    /** The header's numbers for how the tiles are compressed. */
    public static final int GZIP = 2;
    public static final int BROTLI = 3;

    private static final byte[] METADATA = gzip("{\"vector_layers\":[{\"id\":\"rail\"}]}".getBytes());

    private PmTilesFixture() {
    }

    public static byte[] write(int minZoom, int maxZoom, double[] boundsDeg, boolean leaf, List<Tile> tiles) {
        return write(minZoom, maxZoom, boundsDeg, leaf ? tiles.size() : 0, GZIP, tiles);
    }

    /** With entriesPerLeaf 0 the root holds every entry. */
    public static byte[] write(int minZoom, int maxZoom, double[] boundsDeg, int entriesPerLeaf, int tileCompression,
                               List<Tile> tiles) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        long[] offsets = new long[tiles.size()];
        for (int i = 0; i < tiles.size(); i++) {
            offsets[i] = data.size();
            data.writeBytes(tiles.get(i).bytes());
        }
        ByteArrayOutputStream leafDirs = new ByteArrayOutputStream();
        byte[] root;
        if (entriesPerLeaf == 0) {
            root = gzip(directory(tiles, offsets, 0, tiles.size()));
        } else {
            int count = (tiles.size() + entriesPerLeaf - 1) / entriesPerLeaf;
            long[] ids = new long[count];
            long[] lengths = new long[count];
            long[] leafOffsets = new long[count];
            for (int i = 0; i < count; i++) {
                int from = i * entriesPerLeaf;
                byte[] leaf = gzip(directory(tiles, offsets, from, Math.min(from + entriesPerLeaf, tiles.size())));
                ids[i] = tiles.get(from).tileId();
                lengths[i] = leaf.length;
                leafOffsets[i] = leafDirs.size();
                leafDirs.writeBytes(leaf);
            }
            root = gzip(directory(ids, new long[count], lengths, leafOffsets));
        }
        byte[] leaves = leafDirs.toByteArray();
        long rootOffset = PmTiles.HEADER_BYTES;
        long leavesOffset = rootOffset + root.length;
        long dataOffset = leavesOffset + leaves.length;
        ByteBuffer header = ByteBuffer.allocate(PmTiles.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        header.put("PMTiles".getBytes()).put((byte) 3);
        header.putLong(rootOffset).putLong(root.length);
        header.putLong(dataOffset + data.size()).putLong(METADATA.length);
        header.putLong(leavesOffset).putLong(leaves.length);
        header.putLong(dataOffset).putLong(data.size());
        header.putLong(tiles.size()).putLong(tiles.size()).putLong(tiles.size());
        header.put((byte) 1).put((byte) 2).put((byte) tileCompression).put((byte) 1);
        header.put((byte) minZoom).put((byte) maxZoom);
        for (double deg : boundsDeg) header.putInt((int) Math.round(deg * 1e7));
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.writeBytes(header.array());
        file.writeBytes(root);
        file.writeBytes(leaves);
        file.writeBytes(data.toByteArray());
        file.writeBytes(METADATA);
        return file.toByteArray();
    }

    public static byte[] gzip(byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static byte[] directory(List<Tile> tiles, long[] offsets, int from, int to) {
        List<Tile> part = tiles.subList(from, to);
        return directory(part.stream().mapToLong(Tile::tileId).toArray(),
                part.stream().mapToLong(Tile::runLength).toArray(),
                part.stream().mapToLong(tile -> tile.bytes().length).toArray(), Arrays.copyOfRange(offsets, from, to));
    }

    private static byte[] directory(long[] tileIds, long[] runLengths, long[] lengths, long[] offsets) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(OsmPbfTestFiles.varint(tileIds.length));
        long last = 0;
        for (long id : tileIds) {
            out.writeBytes(OsmPbfTestFiles.varint(id - last));
            last = id;
        }
        for (long run : runLengths) out.writeBytes(OsmPbfTestFiles.varint(run));
        for (long length : lengths) out.writeBytes(OsmPbfTestFiles.varint(length));
        for (int i = 0; i < offsets.length; i++) {
            boolean follows = i > 0 && offsets[i] == offsets[i - 1] + lengths[i - 1];
            out.writeBytes(OsmPbfTestFiles.varint(follows ? 0 : offsets[i] + 1));
        }
        return out.toByteArray();
    }
}
