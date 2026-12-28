package com.railradius.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/**
 * Writes small PMTiles v3 files as Planetiler does: gzipped directories, the tiles in tile ID order. With leaf, the
 * root directory points to one leaf directory holding the entries.
 */
public final class PmTilesFixture {

    /** Tiles tileId to tileId + runLength - 1, all with these (already compressed) bytes. */
    public record Tile(long tileId, int runLength, byte[] bytes) {
    }

    private static final byte[] METADATA = gzip("{\"vector_layers\":[{\"id\":\"rail\"}]}".getBytes());

    private PmTilesFixture() {
    }

    public static byte[] write(int minZoom, int maxZoom, double[] boundsDeg, boolean leaf, List<Tile> tiles) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        long[] offsets = new long[tiles.size()];
        for (int i = 0; i < tiles.size(); i++) {
            offsets[i] = data.size();
            data.writeBytes(tiles.get(i).bytes());
        }
        byte[] entries = gzip(directory(tiles.stream().mapToLong(Tile::tileId).toArray(),
                tiles.stream().mapToLong(Tile::runLength).toArray(),
                tiles.stream().mapToLong(tile -> tile.bytes().length).toArray(), offsets));
        byte[] root = leaf
                ? gzip(directory(new long[] {tiles.getFirst().tileId()}, new long[] {0}, new long[] {entries.length},
                        new long[] {0}))
                : entries;
        byte[] leaves = leaf ? entries : new byte[0];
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
        header.put((byte) 1).put((byte) 2).put((byte) 2).put((byte) 1);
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

    private static byte[] directory(long[] tileIds, long[] runLengths, long[] lengths, long[] offsets) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        varint(out, tileIds.length);
        long last = 0;
        for (long id : tileIds) {
            varint(out, id - last);
            last = id;
        }
        for (long run : runLengths) varint(out, run);
        for (long length : lengths) varint(out, length);
        for (int i = 0; i < offsets.length; i++) {
            boolean follows = i > 0 && offsets[i] == offsets[i - 1] + lengths[i - 1];
            varint(out, follows ? 0 : offsets[i] + 1);
        }
        return out.toByteArray();
    }

    private static void varint(ByteArrayOutputStream out, long value) {
        while (value >= 0x80) {
            out.write((int) (value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }
}
