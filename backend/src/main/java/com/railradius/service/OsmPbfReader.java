package com.railradius.service;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ForkJoinPool;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads the ways, nodes and relations of an OpenStreetMap .osm.pbf file for the track network (#110), the station
 * names (#205) and the rail lines without timetable (#247): the file's blocks, raw or zlib-compressed, inflated on
 * several threads and visited in file order (#143).
 * Nodes only in the dense form, which is all Geofabrik's extracts and osmium's output hold.
 */
final class OsmPbfReader {

    /** Sees a way that has the required key, with its ID, its node IDs in order and all its tags. */
    interface WayVisitor {
        void way(long id, long[] nodeIds, Map<String, String> tags);
    }

    /** Sees a relation that has the required tag, with its members in order and all its tags. */
    interface RelationVisitor {
        void relation(List<Member> members, Map<String, String> tags);
    }

    enum MemberType { NODE, WAY, RELATION }

    record Member(MemberType type, long id, String role) {}

    /** Sees a node's ID and position in 1e-7 degrees, OSM's own precision. */
    interface NodeVisitor {
        void node(long id, int latE7, int lonE7);
    }

    /** Sees a node that has tags, with its ID, its position in 1e-7 degrees and all its tags. */
    interface TaggedNodeVisitor {
        void node(long id, int latE7, int lonE7, Map<String, String> tags);
    }

    private static final String DATA_BLOCK = "OSMData";
    // Header and block fields of the OSM PBF format (fileformat.proto, osmformat.proto)
    private static final int HEADER_TYPE = 1, HEADER_DATA_SIZE = 3;
    private static final int BLOB_RAW = 1, BLOB_RAW_SIZE = 2, BLOB_ZLIB = 3;
    private static final int BLOCK_STRINGS = 1, BLOCK_GROUP = 2, BLOCK_GRANULARITY = 17;
    private static final int BLOCK_LAT_OFFSET = 19, BLOCK_LON_OFFSET = 20;
    private static final int STRING = 1;
    private static final int GROUP_DENSE = 2, GROUP_WAY = 3, GROUP_RELATION = 4;
    private static final int DENSE_ID = 1, DENSE_LAT = 8, DENSE_LON = 9, DENSE_KEYS_VALS = 10;
    private static final int WAY_ID = 1, WAY_KEYS = 2, WAY_VALUES = 3, WAY_REFS = 8;
    private static final int RELATION_KEYS = 2, RELATION_VALUES = 3;
    private static final int RELATION_ROLES = 8, RELATION_MEMBER_IDS = 9, RELATION_MEMBER_TYPES = 10;
    private static final int DEFAULT_GRANULARITY_NANODEG = 100;
    private static final int NANODEG_PER_E7 = 100;
    // Inflating dominates the read (#135). A few blocks per pool thread, so one slow block doesn't leave the others
    // idle, and few in all, so the heap stays flat however large the file: Geofabrik's blocks inflate to about 1 MB,
    // and the format caps one at 32 MiB
    private static final int BLOCKS_IN_FLIGHT = 4 * Math.max(1, ForkJoinPool.getCommonPoolParallelism());

    private OsmPbfReader() {
    }

    static void readWays(Path file, String requiredKey, WayVisitor visitor) throws IOException {
        byte[] key = requiredKey.getBytes(StandardCharsets.UTF_8);
        eachBlock(file, block -> {
            int keyIndex = block.indexOf(key);
            if (keyIndex < 0) return;
            for (ProtobufCursor group : block.groups()) {
                while (group.next()) {
                    if (group.field() == GROUP_WAY) {
                        way(block, group.message(), keyIndex, visitor);
                    } else {
                        group.skip();
                    }
                }
            }
        });
    }

    /** Relations whose tag requiredKey has requiredValue. */
    static void readRelations(Path file, String requiredKey, String requiredValue, RelationVisitor visitor)
            throws IOException {
        byte[] key = requiredKey.getBytes(StandardCharsets.UTF_8);
        byte[] value = requiredValue.getBytes(StandardCharsets.UTF_8);
        eachBlock(file, block -> {
            int keyIndex = block.indexOf(key);
            int valueIndex = block.indexOf(value);
            if (keyIndex < 0 || valueIndex < 0) return;
            for (ProtobufCursor group : block.groups()) {
                while (group.next()) {
                    if (group.field() == GROUP_RELATION) {
                        relation(block, group.message(), keyIndex, valueIndex, visitor);
                    } else {
                        group.skip();
                    }
                }
            }
        });
    }

    static void readNodes(Path file, NodeVisitor visitor) throws IOException {
        eachDenseGroup(file, (block, dense) -> denseNodes(block, dense, visitor));
    }

    static void readTaggedNodes(Path file, TaggedNodeVisitor visitor) throws IOException {
        eachDenseGroup(file, (block, dense) -> taggedDenseNodes(block, dense, visitor));
    }

    private static void eachDenseGroup(Path file, BiConsumer<Block, ProtobufCursor> action) throws IOException {
        eachBlock(file, block -> {
            for (ProtobufCursor group : block.groups()) {
                while (group.next()) {
                    if (group.field() == GROUP_DENSE) {
                        action.accept(block, group.message());
                    } else {
                        group.skip();
                    }
                }
            }
        });
    }

    private static void way(Block block, ProtobufCursor way, int keyIndex, WayVisitor visitor) {
        long id = 0;
        long[] keys = {}, values = {}, refs = {};
        while (way.next()) {
            switch (way.field()) {
                case WAY_ID -> id = way.varint();
                case WAY_KEYS -> keys = varints(way.message(), false);
                case WAY_VALUES -> values = varints(way.message(), false);
                case WAY_REFS -> refs = varints(way.message(), true);
                default -> way.skip();
            }
        }
        if (Arrays.stream(keys).noneMatch(k -> k == keyIndex)) return;
        Map<String, String> tags = new HashMap<>();
        for (int i = 0; i < keys.length; i++) tags.put(block.string(keys[i]), block.string(values[i]));
        visitor.way(id, refs, tags);
    }

    private static void relation(Block block, ProtobufCursor relation, int keyIndex, int valueIndex,
                                 RelationVisitor visitor) {
        long[] keys = {}, values = {}, roles = {}, memberIds = {}, memberTypes = {};
        while (relation.next()) {
            switch (relation.field()) {
                case RELATION_KEYS -> keys = varints(relation.message(), false);
                case RELATION_VALUES -> values = varints(relation.message(), false);
                case RELATION_ROLES -> roles = varints(relation.message(), false);
                case RELATION_MEMBER_IDS -> memberIds = varints(relation.message(), true);
                case RELATION_MEMBER_TYPES -> memberTypes = varints(relation.message(), false);
                default -> relation.skip();
            }
        }
        boolean wanted = false;
        for (int i = 0; i < keys.length; i++) wanted |= keys[i] == keyIndex && values[i] == valueIndex;
        if (!wanted) return;
        Map<String, String> tags = new HashMap<>();
        for (int i = 0; i < keys.length; i++) tags.put(block.string(keys[i]), block.string(values[i]));
        MemberType[] types = MemberType.values();
        List<Member> members = new ArrayList<>(memberIds.length);
        for (int i = 0; i < memberIds.length; i++) {
            members.add(new Member(types[(int) memberTypes[i]], memberIds[i], block.string(roles[i])));
        }
        visitor.relation(members, tags);
    }

    private static void denseNodes(Block block, ProtobufCursor dense, NodeVisitor visitor) {
        ProtobufCursor ids = null, lats = null, lons = null;
        while (dense.next()) {
            switch (dense.field()) {
                case DENSE_ID -> ids = dense.message();
                case DENSE_LAT -> lats = dense.message();
                case DENSE_LON -> lons = dense.message();
                default -> dense.skip();
            }
        }
        if (ids == null || lats == null || lons == null) return;
        long id = 0, lat = 0, lon = 0;
        while (ids.hasMore()) {
            id += ids.signedVarint();
            lat += lats.signedVarint();
            lon += lons.signedVarint();
            visitor.node(id, block.e7(lat, block.latOffsetNanodeg), block.e7(lon, block.lonOffsetNanodeg));
        }
    }

    /** Dense nodes' tags are one list of string indices for all nodes: each node's keys and values, then a 0. */
    private static void taggedDenseNodes(Block block, ProtobufCursor dense, TaggedNodeVisitor visitor) {
        ProtobufCursor ids = null, lats = null, lons = null, keysVals = null;
        while (dense.next()) {
            switch (dense.field()) {
                case DENSE_ID -> ids = dense.message();
                case DENSE_LAT -> lats = dense.message();
                case DENSE_LON -> lons = dense.message();
                case DENSE_KEYS_VALS -> keysVals = dense.message();
                default -> dense.skip();
            }
        }
        if (ids == null || lats == null || lons == null || keysVals == null) return;
        long id = 0, lat = 0, lon = 0;
        while (ids.hasMore()) {
            id += ids.signedVarint();
            lat += lats.signedVarint();
            lon += lons.signedVarint();
            Map<String, String> tags = new HashMap<>();
            for (long key = keysVals.varint(); key != 0; key = keysVals.varint()) {
                tags.put(block.string(key), block.string(keysVals.varint()));
            }
            if (!tags.isEmpty()) {
                visitor.node(id, block.e7(lat, block.latOffsetNanodeg), block.e7(lon, block.lonOffsetNanodeg), tags);
            }
        }
    }

    /** A packed list; delta-coded ones are signed and each value adds to the one before. */
    private static long[] varints(ProtobufCursor packed, boolean deltaCoded) {
        long[] values = new long[16];
        int count = 0;
        long previous = 0;
        while (packed.hasMore()) {
            if (count == values.length) values = Arrays.copyOf(values, count * 2);
            long value = deltaCoded ? previous + packed.signedVarint() : packed.varint();
            values[count++] = value;
            previous = value;
        }
        return Arrays.copyOf(values, count);
    }

    /**
     * Reads the blobs in order on this thread and inflates and parses them on the common pool, at most
     * {@link #BLOCKS_IN_FLIGHT} at once; the action sees each block on this thread, in file order.
     */
    private static void eachBlock(Path file, Consumer<Block> action) throws IOException {
        Deque<CompletableFuture<Block>> inFlight = new ArrayDeque<>();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            for (byte[] blob = nextDataBlob(in); blob != null; blob = nextDataBlob(in)) {
                if (inFlight.size() == BLOCKS_IN_FLIGHT) action.accept(join(inFlight.removeFirst()));
                byte[] data = blob;
                inFlight.addLast(CompletableFuture.supplyAsync(() -> Block.parse(blobData(data))));
            }
        }
        while (!inFlight.isEmpty()) action.accept(join(inFlight.removeFirst()));
    }

    private static Block join(CompletableFuture<Block> block) throws IOException {
        try {
            return block.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof UncheckedIOException io) throw io.getCause();
            throw e;
        }
    }

    /** The next data block's blob, skipping the header and other blob types; null at the end of the file. */
    private static byte[] nextDataBlob(DataInputStream in) throws IOException {
        while (true) {
            int headerLength;
            try {
                headerLength = in.readInt();
            } catch (EOFException end) {
                return null;
            }
            ProtobufCursor header = new ProtobufCursor(in.readNBytes(headerLength));
            String type = "";
            int dataSize = 0;
            while (header.next()) {
                switch (header.field()) {
                    case HEADER_TYPE -> type = new String(header.bytes(), StandardCharsets.UTF_8);
                    case HEADER_DATA_SIZE -> dataSize = (int) header.varint();
                    default -> header.skip();
                }
            }
            byte[] blob = in.readNBytes(dataSize);
            if (DATA_BLOCK.equals(type)) return blob;
        }
    }

    /** Throws unchecked, so it can run as a pool task; {@link #join} turns it back into the IOException. */
    private static byte[] blobData(byte[] blob) {
        try {
            return inflate(blob);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] inflate(byte[] blob) throws IOException {
        ProtobufCursor cursor = new ProtobufCursor(blob);
        int rawSize = 0;
        byte[] zlib = null;
        while (cursor.next()) {
            switch (cursor.field()) {
                case BLOB_RAW -> {
                    return cursor.bytes();
                }
                case BLOB_RAW_SIZE -> rawSize = (int) cursor.varint();
                case BLOB_ZLIB -> zlib = cursor.bytes();
                default -> cursor.skip();
            }
        }
        if (zlib == null) throw new IOException("A block is neither raw nor zlib-compressed");
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(zlib);
            byte[] data = new byte[rawSize];
            int length = inflater.inflate(data);
            if (length != rawSize) throw new IOException("A block inflates to " + length + " of " + rawSize + " bytes");
            return data;
        } catch (DataFormatException e) {
            throw new IOException("A block is no valid zlib data", e);
        } finally {
            inflater.end();
        }
    }

    /** One primitive block: its string table, position offsets and groups, read before the groups are visited. */
    private record Block(byte[][] strings, List<ProtobufCursor> groups, long granularityNanodeg,
                         long latOffsetNanodeg, long lonOffsetNanodeg) {

        static Block parse(byte[] data) {
            ProtobufCursor cursor = new ProtobufCursor(data);
            List<byte[]> strings = new ArrayList<>();
            List<ProtobufCursor> groups = new ArrayList<>();
            long granularity = DEFAULT_GRANULARITY_NANODEG, latOffset = 0, lonOffset = 0;
            while (cursor.next()) {
                switch (cursor.field()) {
                    case BLOCK_STRINGS -> {
                        ProtobufCursor table = cursor.message();
                        while (table.next()) {
                            if (table.field() == STRING) strings.add(table.bytes()); else table.skip();
                        }
                    }
                    case BLOCK_GROUP -> groups.add(cursor.message());
                    case BLOCK_GRANULARITY -> granularity = cursor.varint();
                    case BLOCK_LAT_OFFSET -> latOffset = cursor.varint();
                    case BLOCK_LON_OFFSET -> lonOffset = cursor.varint();
                    default -> cursor.skip();
                }
            }
            return new Block(strings.toArray(byte[][]::new), groups, granularity, latOffset, lonOffset);
        }

        int indexOf(byte[] string) {
            for (int i = 0; i < strings.length; i++) {
                if (Arrays.equals(strings[i], string)) return i;
            }
            return -1;
        }

        String string(long index) {
            return new String(strings[(int) index], StandardCharsets.UTF_8);
        }

        int e7(long coded, long offsetNanodeg) {
            return (int) ((offsetNanodeg + granularityNanodeg * coded) / NANODEG_PER_E7);
        }
    }
}
