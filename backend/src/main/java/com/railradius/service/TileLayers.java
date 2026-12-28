package com.railradius.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Joins two PMTiles archives ({@link PmTiles}) of different layers into one, as if Planetiler had built both layers in
 * one run: a vector tile is a list of layers, so the inflated bytes of both tiles one after the other are the tile
 * with the layers of both. Lets scripts/rail-tiles.sh keep the rail layer, which changes only with the OSM extract,
 * and build only the lines without timetable for a new store (#247). A tile that one archive alone has is copied as
 * stored. The file is laid out as Planetiler does: header and root directory in the first 16 KB, then the tiles, the
 * metadata and the leaf directories.
 */
final class TileLayers {

    private static final int FIRST_TILE_OFFSET = 16_384;
    private static final int ENTRIES_PER_LEAF = 4_096;
    // Planetiler's step when the root directory grows too large for the first 16 KB
    private static final double LEAF_GROWTH = 1.2;
    private static final String VECTOR_LAYERS = "vector_layers";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private TileLayers() {
    }

    /** An archive in memory: its index and bytes, and its tiles' entries with every run laid out. */
    private record Archive(PmTiles index, byte[] file, List<PmTiles.Entry> tiles) {

        static Archive read(Path path) throws IOException {
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
                PmTiles index = PmTiles.read(channel);
                if (!index.tileGzipped()) throw new IOException(path + " has tiles that are not gzipped");
                ByteBuffer file = ByteBuffer.allocate(Math.toIntExact(channel.size()));
                while (file.hasRemaining() && channel.read(file) >= 0) { }
                List<PmTiles.Entry> tiles = new ArrayList<>(index.entries().size());
                for (PmTiles.Entry entry : index.entries()) {
                    for (long run = 0; run < entry.runLength(); run++) {
                        tiles.add(new PmTiles.Entry(entry.tileId() + run, entry.offset(), entry.length(), 1));
                    }
                }
                return new Archive(index, file.array(), tiles);
            }
        }

        byte[] stored(PmTiles.Entry tile) {
            int from = Math.toIntExact(index.tileDataOffset() + tile.offset());
            return Arrays.copyOfRange(file, from, from + tile.length());
        }

        JsonNode metadata() throws IOException {
            ByteBuffer header = ByteBuffer.wrap(index.header()).order(ByteOrder.LITTLE_ENDIAN);
            int from = Math.toIntExact(header.getLong(PmTiles.METADATA_OFFSET));
            return JSON.readTree(gunzip(file, from, Math.toIntExact(header.getLong(PmTiles.METADATA_OFFSET + 8))));
        }
    }

    /** A tile of the joined archive: from the lower archive, the upper one, or both; the other is null. */
    private record JoinedTile(long id, PmTiles.Entry lower, PmTiles.Entry upper) {

        /** Tiles with the same bytes in both archives have the same bytes here. */
        List<Long> content() {
            return List.of(lower == null ? -1L : lower.offset(), upper == null ? -1L : upper.offset());
        }
    }

    /** Writes the lower archive with the upper one's layers added after its own; bounds and texts are the lower's. */
    static void join(Path lowerFile, Path upperFile, Path joinedFile) throws IOException {
        Archive lower = Archive.read(lowerFile);
        Archive upper = Archive.read(upperFile);
        List<JoinedTile> tiles = joinedTiles(lower.tiles, upper.tiles);
        // Only the tiles that both have cost time, and each can be made on its own
        byte[][] bytes = IntStream.range(0, tiles.size()).parallel()
                .mapToObj(i -> bytes(tiles.get(i), lower, upper)).toArray(byte[][]::new);
        ObjectNode metadata = (ObjectNode) lower.metadata();
        ((ArrayNode) metadata.get(VECTOR_LAYERS)).addAll((ArrayNode) upper.metadata().get(VECTOR_LAYERS));
        write(joinedFile, lower.index.header(), gzip(JSON.writeValueAsBytes(metadata)), tiles.size(),
                Layout.of(tiles, bytes));
    }

    private static List<JoinedTile> joinedTiles(List<PmTiles.Entry> lower, List<PmTiles.Entry> upper) {
        List<JoinedTile> tiles = new ArrayList<>(lower.size() + upper.size());
        int l = 0, u = 0;
        while (l < lower.size() || u < upper.size()) {
            long lowerId = l < lower.size() ? lower.get(l).tileId() : Long.MAX_VALUE;
            long upperId = u < upper.size() ? upper.get(u).tileId() : Long.MAX_VALUE;
            tiles.add(new JoinedTile(Math.min(lowerId, upperId), lowerId <= upperId ? lower.get(l++) : null,
                    upperId <= lowerId ? upper.get(u++) : null));
        }
        return tiles;
    }

    private static byte[] bytes(JoinedTile tile, Archive lower, Archive upper) {
        if (tile.upper == null) return lower.stored(tile.lower);
        if (tile.lower == null) return upper.stored(tile.upper);
        try {
            byte[] below = lower.stored(tile.lower), above = upper.stored(tile.upper);
            ByteArrayOutputStream both = new ByteArrayOutputStream();
            both.writeBytes(gunzip(below, 0, below.length));
            both.writeBytes(gunzip(above, 0, above.length));
            return gzip(both.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The tiles' bytes one after the other, the entries that point into them and the number of different tiles. */
    private record Layout(byte[] data, List<PmTiles.Entry> entries, int contents) {

        static Layout of(List<JoinedTile> tiles, byte[][] bytes) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            Map<List<Long>, Long> offsets = new HashMap<>();
            List<PmTiles.Entry> entries = new ArrayList<>(tiles.size());
            for (int i = 0; i < tiles.size(); i++) {
                byte[] tileBytes = bytes[i];
                Long known = offsets.putIfAbsent(tiles.get(i).content(), (long) data.size());
                long offset = known != null ? known : data.size();
                if (known == null) data.writeBytes(tileBytes);
                PmTiles.Entry last = entries.isEmpty() ? null : entries.getLast();
                if (last != null && last.offset() == offset && last.tileId() + last.runLength() == tiles.get(i).id) {
                    entries.set(entries.size() - 1,
                            new PmTiles.Entry(last.tileId(), offset, last.length(), last.runLength() + 1));
                } else {
                    entries.add(new PmTiles.Entry(tiles.get(i).id, offset, tileBytes.length, 1));
                }
            }
            return new Layout(data.toByteArray(), entries, offsets.size());
        }
    }

    private static void write(Path file, byte[] lowerHeader, byte[] metadata, long tileCount, Layout layout)
            throws IOException {
        Directories directories = Directories.of(layout.entries);
        long metadataOffset = FIRST_TILE_OFFSET + layout.data.length;
        // Zooms, bounds, centre and the compressions stay the lower archive's
        ByteBuffer header = ByteBuffer.wrap(lowerHeader.clone()).order(ByteOrder.LITTLE_ENDIAN);
        header.position(PmTiles.ROOT_OFFSET);
        header.putLong(PmTiles.HEADER_BYTES).putLong(directories.root.length);
        header.putLong(metadataOffset).putLong(metadata.length);
        header.putLong(metadataOffset + metadata.length).putLong(directories.leaves.length);
        header.putLong(FIRST_TILE_OFFSET).putLong(layout.data.length);
        header.putLong(tileCount).putLong(layout.entries.size()).putLong(layout.contents);
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            ByteBuffer first = ByteBuffer.allocate(FIRST_TILE_OFFSET).put(header.array()).put(directories.root);
            for (ByteBuffer part : new ByteBuffer[] {first.rewind(), ByteBuffer.wrap(layout.data),
                ByteBuffer.wrap(metadata), ByteBuffer.wrap(directories.leaves)}) {
                while (part.hasRemaining()) out.write(part);
            }
        }
    }

    /** The gzipped root directory, small enough to follow the header, and the leaf directories it points to if any. */
    private record Directories(byte[] root, byte[] leaves) {

        static Directories of(List<PmTiles.Entry> entries) throws IOException {
            int rootLimit = FIRST_TILE_OFFSET - PmTiles.HEADER_BYTES;
            byte[] all = gzip(directory(entries));
            if (all.length < rootLimit) return new Directories(all, new byte[0]);
            int perLeaf = ENTRIES_PER_LEAF;
            while (true) {
                ByteArrayOutputStream leaves = new ByteArrayOutputStream();
                List<PmTiles.Entry> root = new ArrayList<>();
                for (int from = 0; from < entries.size(); from += perLeaf) {
                    byte[] leaf = gzip(directory(entries.subList(from, Math.min(from + perLeaf, entries.size()))));
                    // A run of 0 tells a leaf directory from a tile
                    root.add(new PmTiles.Entry(entries.get(from).tileId(), leaves.size(), leaf.length, 0));
                    leaves.writeBytes(leaf);
                }
                byte[] rootBytes = gzip(directory(root));
                if (rootBytes.length < rootLimit) return new Directories(rootBytes, leaves.toByteArray());
                perLeaf = (int) (perLeaf * LEAF_GROWTH);
            }
        }

        private static byte[] directory(List<PmTiles.Entry> entries) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            varint(out, entries.size());
            long last = 0;
            for (PmTiles.Entry entry : entries) {
                varint(out, entry.tileId() - last);
                last = entry.tileId();
            }
            for (PmTiles.Entry entry : entries) varint(out, entry.runLength());
            for (PmTiles.Entry entry : entries) varint(out, entry.length());
            long end = -1;
            for (PmTiles.Entry entry : entries) {
                // 0 means right after the previous entry
                varint(out, entry.offset() == end ? 0 : entry.offset() + 1);
                end = entry.offset() + entry.length();
            }
            return out.toByteArray();
        }

        private static void varint(ByteArrayOutputStream out, long value) {
            long rest = value;
            while (rest >= 0x80) {
                out.write((int) (rest & 0x7f) | 0x80);
                rest >>>= 7;
            }
            out.write((int) rest);
        }
    }

    private static byte[] gunzip(byte[] bytes, int from, int length) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes, from, length))) {
            return in.readAllBytes();
        }
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(bytes);
        }
        return out.toByteArray();
    }
}
