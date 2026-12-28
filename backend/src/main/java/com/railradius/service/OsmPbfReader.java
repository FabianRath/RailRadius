package com.railradius.service;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads the ways, nodes and relations of an OpenStreetMap .osm.pbf file for the track network (#110), the station
 * names (#205) and the rail lines without timetable (#247): the file's blocks, raw or zlib-compressed, inflated and
 * decoded on several threads and visited in file order (#143). In a file sorted by type, as osmium's output is, a read
 * takes only the blocks of the type it asks for, so the few with ways or relations cost no pass over all the nodes.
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

    /** Sees the place of a node in the list of wanted IDs and its position in 1e-7 degrees, OSM's own precision. */
    interface PositionVisitor {
        void position(int index, int latE7, int lonE7);
    }

    /** Sees a node that has tags, with its ID, its position in 1e-7 degrees and all its tags. */
    interface TaggedNodeVisitor {
        void node(long id, int latE7, int lonE7, Map<String, String> tags);
    }

    private record Way(long id, long[] nodeIds, Map<String, String> tags) {}

    private record Relation(List<Member> members, Map<String, String> tags) {}

    private record TaggedNode(long id, int latE7, int lonE7, Map<String, String> tags) {}

    private static final String HEADER_BLOCK = "OSMHeader", DATA_BLOCK = "OSMData";
    private static final String SORTED = "Sort.Type_then_ID";
    // Header and block fields of the OSM PBF format (fileformat.proto, osmformat.proto)
    private static final int HEADER_TYPE = 1, HEADER_DATA_SIZE = 3;
    private static final int HEADER_OPTIONAL_FEATURES = 5;
    // More than the header of a blob takes: its type, its size and a few bytes of index data
    private static final int BLOB_HEADER_READ_BYTES = 256;
    private static final int BLOB_RAW = 1, BLOB_RAW_SIZE = 2, BLOB_ZLIB = 3;
    private static final int DENSE_ID = 1, DENSE_LAT = 8, DENSE_LON = 9, DENSE_KEYS_VALS = 10;
    private static final int WAY_ID = 1, WAY_KEYS = 2, WAY_VALUES = 3, WAY_REFS = 8;
    private static final int RELATION_KEYS = 2, RELATION_VALUES = 3;
    private static final int RELATION_ROLES = 8, RELATION_MEMBER_IDS = 9, RELATION_MEMBER_TYPES = 10;
    // Inflating dominates the read (#135). A few blocks per pool thread, so one slow block doesn't leave the others
    // idle, and few in all, so the heap stays flat however large the file: Geofabrik's blocks inflate to about 1 MB,
    // and the format caps one at 32 MiB
    private static final int BLOCKS_IN_FLIGHT = 4 * Math.max(1, ForkJoinPool.getCommonPoolParallelism());

    private OsmPbfReader() {
    }

    static void readWays(Path file, String requiredKey, WayVisitor visitor) throws IOException {
        byte[] key = requiredKey.getBytes(StandardCharsets.UTF_8);
        eachBlock(file, OsmPbfBlock.Entity.WAY, block -> {
            List<Way> ways = new ArrayList<>();
            int keyIndex = block.indexOf(key);
            if (keyIndex >= 0) block.each(OsmPbfBlock.GROUP_WAY, way -> way(block, way, keyIndex, ways));
            return ways;
        }, ways -> ways.forEach(way -> visitor.way(way.id, way.nodeIds, way.tags)));
    }

    /** Relations whose tag requiredKey has requiredValue. */
    static void readRelations(Path file, String requiredKey, String requiredValue, RelationVisitor visitor)
            throws IOException {
        byte[] key = requiredKey.getBytes(StandardCharsets.UTF_8);
        byte[] value = requiredValue.getBytes(StandardCharsets.UTF_8);
        eachBlock(file, OsmPbfBlock.Entity.RELATION, block -> {
            List<Relation> relations = new ArrayList<>();
            int keyIndex = block.indexOf(key);
            int valueIndex = block.indexOf(value);
            if (keyIndex >= 0 && valueIndex >= 0) {
                block.each(OsmPbfBlock.GROUP_RELATION,
                        relation -> relation(block, relation, keyIndex, valueIndex, relations));
            }
            return relations;
        }, relations -> relations.forEach(relation -> visitor.relation(relation.members, relation.tags)));
    }

    /**
     * The positions of the wanted nodes, whose IDs ascend, each by its place among them. Called on several threads in
     * no order, as nearly every node of a rail-only extract is wanted: one thread would take longer to see them than
     * all the others to decode them.
     */
    static void readPositions(Path file, long[] wantedIds, PositionVisitor visitor) throws IOException {
        eachBlock(file, OsmPbfBlock.Entity.NODE, block -> {
            block.each(OsmPbfBlock.GROUP_DENSE, dense -> densePositions(block, dense, wantedIds, visitor));
            return block;
        }, block -> { });
    }

    static void readTaggedNodes(Path file, TaggedNodeVisitor visitor) throws IOException {
        eachBlock(file, OsmPbfBlock.Entity.NODE, block -> {
            List<TaggedNode> nodes = new ArrayList<>();
            block.each(OsmPbfBlock.GROUP_DENSE, dense -> taggedDenseNodes(block, dense, nodes));
            return nodes;
        }, nodes -> nodes.forEach(node -> visitor.node(node.id, node.latE7, node.lonE7, node.tags)));
    }

    private static void way(OsmPbfBlock block, ProtobufCursor way, int keyIndex, List<Way> into) {
        long id = 0;
        long[] keys = {}, values = {};
        ProtobufCursor refs = null;
        while (way.next()) {
            switch (way.field()) {
                case WAY_ID -> id = way.varint();
                case WAY_KEYS -> keys = varints(way.message(), false);
                case WAY_VALUES -> values = varints(way.message(), false);
                case WAY_REFS -> refs = way.message();
                default -> way.skip();
            }
        }
        if (Arrays.stream(keys).noneMatch(k -> k == keyIndex)) return;
        into.add(new Way(id, refs == null ? new long[0] : varints(refs, true), block.tags(keys, values)));
    }

    private static void relation(OsmPbfBlock block, ProtobufCursor relation, int keyIndex, int valueIndex,
                                 List<Relation> into) {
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
        MemberType[] types = MemberType.values();
        List<Member> members = new ArrayList<>(memberIds.length);
        for (int i = 0; i < memberIds.length; i++) {
            members.add(new Member(types[(int) memberTypes[i]], memberIds[i], block.string(roles[i])));
        }
        into.add(new Relation(members, block.tags(keys, values)));
    }

    private static void densePositions(OsmPbfBlock block, ProtobufCursor dense, long[] wantedIds,
                                       PositionVisitor visitor) {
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
        // The first wanted ID that is not below the last node's: both lists ascend, so they are walked side by side
        int next = 0;
        long previous = Long.MAX_VALUE;
        while (ids.hasMore()) {
            id += ids.signedVarint();
            lat += lats.signedVarint();
            lon += lons.signedVarint();
            if (id < previous) next = firstAtLeast(wantedIds, id);
            while (next < wantedIds.length && wantedIds[next] < id) next++;
            previous = id;
            if (next == wantedIds.length || wantedIds[next] != id) continue;
            visitor.position(next, block.e7(lat, block.latOffsetNanodeg()), block.e7(lon, block.lonOffsetNanodeg()));
        }
    }

    private static int firstAtLeast(long[] ascending, long value) {
        int index = Arrays.binarySearch(ascending, value);
        return index >= 0 ? index : -index - 1;
    }

    /** Dense nodes' tags are one list of string indices for all nodes: each node's keys and values, then a 0. */
    private static void taggedDenseNodes(OsmPbfBlock block, ProtobufCursor dense, List<TaggedNode> into) {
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
            long key = keysVals.varint();
            if (key == 0) continue;
            Map<String, String> tags = new HashMap<>();
            for (; key != 0; key = keysVals.varint()) tags.put(block.string(key), block.string(keysVals.varint()));
            into.add(new TaggedNode(id, block.e7(lat, block.latOffsetNanodeg()),
                    block.e7(lon, block.lonOffsetNanodeg()), tags));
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
     * Reads the blobs that can hold the entity in order on this thread and has them inflated and decoded on the common
     * pool, at most {@link #BLOCKS_IN_FLIGHT} at once; the action sees what was decoded of each on this thread, in
     * file order.
     */
    private static <T> void eachBlock(Path file, OsmPbfBlock.Entity entity, Function<OsmPbfBlock, T> decode,
                                      Consumer<T> action) throws IOException {
        Deque<CompletableFuture<T>> inFlight = new ArrayDeque<>();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            for (Blob blob : BlobIndex.read(channel).holding(entity)) {
                if (inFlight.size() == BLOCKS_IN_FLIGHT) action.accept(join(inFlight.removeFirst()));
                byte[] data = blob.read(channel);
                inFlight.addLast(CompletableFuture.supplyAsync(() -> decode.apply(OsmPbfBlock.parse(blobData(data)))));
            }
        }
        while (!inFlight.isEmpty()) action.accept(join(inFlight.removeFirst()));
    }

    private static <T> T join(CompletableFuture<T> block) throws IOException {
        try {
            return block.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof UncheckedIOException io) throw io.getCause();
            throw e;
        }
    }

    /** A data blob's place in the file, without its header. */
    private record Blob(long offset, int size) {

        byte[] read(FileChannel channel) throws IOException {
            return bytes(channel, offset, size);
        }
    }

    /** The file's data blobs in order, and whether nodes come first, then ways, then relations. */
    private record BlobIndex(FileChannel channel, List<Blob> blobs, boolean sorted) {

        static BlobIndex read(FileChannel channel) throws IOException {
            List<Blob> blobs = new ArrayList<>();
            boolean sorted = false;
            long offset = 0;
            while (offset < channel.size()) {
                int length = (int) Math.min(BLOB_HEADER_READ_BYTES, channel.size() - offset);
                byte[] start = bytes(channel, offset, length);
                int headerLength = ByteBuffer.wrap(start).getInt();
                if (headerLength > start.length - Integer.BYTES) {
                    start = bytes(channel, offset, Integer.BYTES + headerLength);
                }
                ProtobufCursor header = new ProtobufCursor(Arrays.copyOfRange(start, Integer.BYTES,
                        Integer.BYTES + headerLength));
                String type = "";
                int dataSize = 0;
                while (header.next()) {
                    switch (header.field()) {
                        case HEADER_TYPE -> type = new String(header.bytes(), StandardCharsets.UTF_8);
                        case HEADER_DATA_SIZE -> dataSize = (int) header.varint();
                        default -> header.skip();
                    }
                }
                Blob blob = new Blob(offset + Integer.BYTES + headerLength, dataSize);
                if (DATA_BLOCK.equals(type)) blobs.add(blob);
                if (HEADER_BLOCK.equals(type)) sorted = isSorted(inflate(blob.read(channel)));
                offset = blob.offset + dataSize;
            }
            return new BlobIndex(channel, blobs, sorted);
        }

        private static boolean isSorted(byte[] headerBlock) {
            ProtobufCursor header = new ProtobufCursor(headerBlock);
            boolean sorted = false;
            while (header.next()) {
                if (header.field() == HEADER_OPTIONAL_FEATURES) {
                    sorted |= SORTED.equals(new String(header.bytes(), StandardCharsets.UTF_8));
                } else {
                    header.skip();
                }
            }
            return sorted;
        }

        /** The blobs that can hold the entity: all, unless the file is sorted by type. */
        List<Blob> holding(OsmPbfBlock.Entity entity) throws IOException {
            if (!sorted) return blobs;
            int from = firstWhere(entities -> entities.getLast().compareTo(entity) >= 0);
            int to = firstWhere(entities -> entities.getFirst().compareTo(entity) > 0);
            return blobs.subList(from, to);
        }

        /** The first blob whose entities pass the test, which all blobs after it pass too. */
        private int firstWhere(Predicate<List<OsmPbfBlock.Entity>> test) throws IOException {
            int low = 0, high = blobs.size();
            while (low < high) {
                int middle = (low + high) >>> 1;
                List<OsmPbfBlock.Entity> entities =
                        OsmPbfBlock.parse(inflate(blobs.get(middle).read(channel))).entities();
                if (entities.isEmpty()) throw new IOException("A block of a sorted file holds no entity");
                if (test.test(entities)) high = middle; else low = middle + 1;
            }
            return low;
        }
    }

    private static byte[] bytes(FileChannel channel, long offset, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) throw new EOFException("The file ends early");
        }
        return buffer.array();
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
}
