package com.railradius.service;

import com.railradius.service.OsmObjects.Relation;
import com.railradius.service.OsmObjects.Text;
import com.railradius.service.OsmObjects.Way;
import com.railradius.service.OsmPbfSections.Type;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Reads the ways, nodes and relations of an OpenStreetMap .osm.pbf file for the track network (#110), the station
 * names (#205) and the rail lines without timetable (#247): the file's blocks, inflated and decoded on several threads
 * and visited in file order (#143). In a file sorted by type a read takes only the blocks of the type it asks for
 * ({@link OsmPbfSections}), so the few with ways or relations cost no pass over all the nodes.
 * Nodes only in the dense form, which is all Geofabrik's extracts, osmium's and our own output hold.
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

    // Decoded with the block, on its thread
    private record TaggedWay(long id, long[] nodeIds, Map<String, String> tags) {}

    private record TaggedRelation(List<Member> members, Map<String, String> tags) {}

    private record TaggedNode(long id, int latE7, int lonE7, Map<String, String> tags) {}

    private static final int DENSE_ID = 1, DENSE_LAT = 8, DENSE_LON = 9, DENSE_KEYS_VALS = 10;
    // Small, as much of a rail-only extract is kept as objects while it is in flight: a block or a few
    private static final int CHUNK_BYTES = 512 << 10;

    private OsmPbfReader() {
    }

    static void readWays(Path file, String requiredKey, WayVisitor visitor) throws IOException {
        OsmTagRules rules = new OsmTagRules();
        rules.add(List.of("w/" + requiredKey));
        each(file, Type.WAY, block -> {
            List<TaggedWay> ways = new ArrayList<>();
            eachMatching(block, rules, OsmPbfBlock.GROUP_WAY, matching -> {
                Way way = matching.way();
                ways.add(new TaggedWay(way.id(), way.nodeIds(), strings(way.tags())));
            });
            return ways;
        }, ways -> ways.forEach(way -> visitor.way(way.id, way.nodeIds, way.tags)));
    }

    /** Relations whose tag requiredKey has requiredValue. */
    static void readRelations(Path file, String requiredKey, String requiredValue, RelationVisitor visitor)
            throws IOException {
        OsmTagRules rules = new OsmTagRules();
        rules.add(List.of("r/" + requiredKey + "=" + requiredValue));
        each(file, Type.RELATION, block -> {
            List<TaggedRelation> relations = new ArrayList<>();
            eachMatching(block, rules, OsmPbfBlock.GROUP_RELATION, matching -> {
                Relation relation = matching.relation();
                relations.add(new TaggedRelation(members(relation), strings(relation.tags())));
            });
            return relations;
        }, relations -> relations.forEach(relation -> visitor.relation(relation.members, relation.tags)));
    }

    /**
     * The positions of the wanted nodes, whose IDs ascend, each by its place among them. Called on several threads in
     * no order, as nearly every node of a rail-only extract is wanted: one thread would take longer to see them than
     * all the others to decode them.
     */
    static void readPositions(Path file, long[] wantedIds, PositionVisitor visitor) throws IOException {
        each(file, Type.NODE, block -> {
            block.eachAmongOthers(OsmPbfBlock.GROUP_DENSE, dense -> densePositions(block, dense, wantedIds, visitor));
            return true;
        }, done -> { });
    }

    static void readTaggedNodes(Path file, TaggedNodeVisitor visitor) throws IOException {
        each(file, Type.NODE, block -> {
            List<TaggedNode> nodes = new ArrayList<>();
            block.eachAmongOthers(OsmPbfBlock.GROUP_DENSE, dense -> taggedDenseNodes(block, dense, nodes));
            return nodes;
        }, nodes -> nodes.forEach(node -> visitor.node(node.id, node.latE7, node.lonE7, node.tags)));
    }

    private static <T> void each(Path file, Type type, OsmPbfSections.Decoder<T> decoder, Consumer<T> action)
            throws IOException {
        try (OsmPbfSections sections = new OsmPbfSections(file, CHUNK_BYTES, true)) {
            sections.each(type, decoder, action);
        }
    }

    /** The ways or relations of a block that have a tag the rules want. */
    private static void eachMatching(OsmPbfBlock block, OsmTagRules rules, int groupField,
                                     Consumer<OsmTaggedObject> action) {
        OsmTagRules.InBlock blockRules = rules.new InBlock(block);
        if (blockRules.possible() == 0) return;
        OsmTaggedObject object = new OsmTaggedObject(block);
        block.eachAmongOthers(groupField, message -> {
            object.open(message);
            if (object.matching(blockRules) != 0) action.accept(object);
        });
    }

    private static List<Member> members(Relation relation) {
        List<Member> members = new ArrayList<>(relation.memberIds().length);
        for (int i = 0; i < relation.memberIds().length; i++) {
            members.add(new Member(MemberType.values()[relation.memberTypes()[i]], relation.memberIds()[i],
                    relation.roles()[i].toString()));
        }
        return members;
    }

    /** Keys and values in turn as a map. */
    private static Map<String, String> strings(Text[] tags) {
        Map<String, String> strings = new HashMap<>();
        for (int i = 0; i < tags.length; i += 2) strings.put(tags[i].toString(), tags[i + 1].toString());
        return strings;
    }

    private static void densePositions(OsmPbfBlock block, ProtobufCursor dense, long[] wantedIds,
                                       PositionVisitor visitor) {
        ProtobufCursor ids = new ProtobufCursor(), lats = new ProtobufCursor(), lons = new ProtobufCursor();
        openDense(dense, ids, lats, lons, new ProtobufCursor());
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
            visitor.position(next, (int) block.latE7(lat), (int) block.lonE7(lon));
        }
    }

    private static int firstAtLeast(long[] ascending, long value) {
        int index = Arrays.binarySearch(ascending, value);
        return index >= 0 ? index : -index - 1;
    }

    /** Dense nodes' tags are one list of string indices for all nodes: each node's keys and values, then a 0. */
    private static void taggedDenseNodes(OsmPbfBlock block, ProtobufCursor dense, List<TaggedNode> into) {
        ProtobufCursor ids = new ProtobufCursor(), lats = new ProtobufCursor(), lons = new ProtobufCursor();
        ProtobufCursor keysVals = new ProtobufCursor();
        openDense(dense, ids, lats, lons, keysVals);
        long id = 0, lat = 0, lon = 0;
        // A block without any tags may leave the list out
        while (ids.hasMore() && keysVals.hasMore()) {
            id += ids.signedVarint();
            lat += lats.signedVarint();
            lon += lons.signedVarint();
            long key = keysVals.varint();
            if (key == 0) continue;
            Map<String, String> tags = new HashMap<>();
            for (; key != 0; key = keysVals.varint()) {
                tags.put(block.text((int) key).toString(), block.text((int) keysVals.varint()).toString());
            }
            into.add(new TaggedNode(id, (int) block.latE7(lat), (int) block.lonE7(lon), tags));
        }
    }

    private static void openDense(ProtobufCursor dense, ProtobufCursor ids, ProtobufCursor lats, ProtobufCursor lons,
                                  ProtobufCursor keysVals) {
        while (dense.next()) {
            switch (dense.field()) {
                case DENSE_ID -> dense.open(ids);
                case DENSE_LAT -> dense.open(lats);
                case DENSE_LON -> dense.open(lons);
                case DENSE_KEYS_VALS -> dense.open(keysVals);
                default -> dense.skip();
            }
        }
    }
}
