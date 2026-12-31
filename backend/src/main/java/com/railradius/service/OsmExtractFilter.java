package com.railradius.service;

import com.railradius.service.OsmObjects.Node;
import com.railradius.service.OsmObjects.Relation;
import com.railradius.service.OsmObjects.Way;
import com.railradius.service.OsmPbfFormat.Group;
import com.railradius.service.OsmPbfSections.Type;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Writes small copies of a sorted .osm.pbf file, each with the objects its tag filters match and all they refer to:
 * the same objects as "osmium tags-filter", which needs four reads of the file for relations. This reads it once,
 * from the back: relations first, as they name ways and nodes, then ways, which name nodes, then nodes. A build
 * tool, run by scripts/rail-extract.sh.
 * As in osmium, a matching relation brings its member relations, theirs in turn, and the ways and nodes of all of
 * them; a matching or referenced way brings its nodes. A copy with --own-members-only takes no member relations.
 * scripts/rail-extract.sh keeps a copy as long as the extract and the filters are the same: after a change here or in a
 * class it uses that changes what the copies hold, raise FILTER_VERSION there.
 */
@Slf4j
public final class OsmExtractFilter {

    private static final String OUTPUT_OPTION = "--output=";
    // For the base map: its countries and states have their provinces and municipalities as members, down to the last
    private static final String OWN_MEMBERS_OPTION = "--own-members-only";

    /** One file to write: its filters, and which objects they and its relations have asked for so far. */
    private static final class Copy {
        private final int[] ruleBits;
        private final OsmPbfCopyWriter writer;
        private final boolean followsRelations;
        // Up to 24,000 relations; the objects they refer to are only kept by number
        private final Set<Long> relations = new HashSet<>();
        private final IdSet.Builder wayBuilder = new IdSet.Builder();
        private final IdSet.Builder nodeBuilder = new IdSet.Builder();
        private IdSet ways, nodes;

        Copy(int[] ruleBits, OsmPbfCopyWriter writer, boolean followsRelations) {
            this.ruleBits = ruleBits;
            this.writer = writer;
            this.followsRelations = followsRelations;
        }

        int rules(Type type) {
            return ruleBits[type.ordinal()];
        }

        /** Notes the nodes and ways a written relation refers to, for their passes. */
        void keepMembers(Relation relation) {
            for (int m = 0; m < relation.memberIds().length; m++) {
                long id = relation.memberIds()[m];
                switch (Type.values()[relation.memberTypes()[m]]) {
                    case NODE -> nodeBuilder.add(id);
                    case WAY -> wayBuilder.add(id);
                    case RELATION -> { }
                }
            }
        }
    }

    /**
     * What the first look at a block of relations gives: matches by copy, and links, each one relation and the
     * relations it has as members, the relation first.
     */
    private record RelationLinks(long firstId, long lastId, List<List<Long>> matching, List<long[]> relationLinks) {}

    /** The objects of a block to write, by copy. */
    private record Selected<T>(long firstId, long lastId, List<List<T>> byCopy) {}

    private final OsmPbfSections file;
    private final OsmTagRules rules;
    private final List<Copy> copies;
    private final ThreadLocal<NodeColumns> columns = ThreadLocal.withInitial(NodeColumns::new);
    private long lastId;

    private OsmExtractFilter(OsmPbfSections file, OsmTagRules rules, List<Copy> copies) {
        this.file = file;
        this.rules = rules;
        this.copies = copies;
    }

    /**
     * Arguments: the .osm.pbf file, then for each copy --output=file, its filters as osmium writes them, and
     * --own-members-only if wanted.
     */
    public static void main(String[] args) throws IOException {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "Usage: OsmExtractFilter <file.osm.pbf> (--output=<copy> <filter>...)...");
        }
        List<Path> outputs = new ArrayList<>();
        List<List<String>> filters = new ArrayList<>();
        for (String arg : Arrays.copyOfRange(args, 1, args.length)) {
            if (arg.startsWith(OUTPUT_OPTION)) {
                outputs.add(Path.of(arg.substring(OUTPUT_OPTION.length())));
                filters.add(new ArrayList<>());
            } else {
                filters.getLast().add(arg);
            }
        }
        filter(Path.of(args[0]), outputs, filters);
    }

    static void filter(Path source, List<Path> outputs, List<List<String>> filters) throws IOException {
        OsmTagRules rules = new OsmTagRules();
        List<Copy> copies = new ArrayList<>();
        try (OsmPbfSections file = new OsmPbfSections(source)) {
            try {
                for (int c = 0; c < outputs.size(); c++) {
                    List<String> expressions = new ArrayList<>(filters.get(c));
                    boolean followsRelations = !expressions.remove(OWN_MEMBERS_OPTION);
                    copies.add(new Copy(rules.add(expressions),
                            new OsmPbfCopyWriter(outputs.get(c), file.headerBlob()), followsRelations));
                }
                new OsmExtractFilter(file, rules, copies).run();
            } finally {
                for (Copy copy : copies) copy.writer.close();
            }
        }
    }

    private void run() throws IOException {
        if (copies.stream().anyMatch(copy -> copy.rules(Type.RELATION) != 0)) {
            findRelations();
            // A second look at the relations, about 1 % of a planet, for the members of those found through others
            each(Type.RELATION, this::selectRelations, this::takeRelations);
        }
        for (Copy copy : copies) copy.ways = copy.wayBuilder.build();
        if (copies.stream().anyMatch(copy -> copy.rules(Type.WAY) != 0 || !copy.ways.isEmpty())) {
            each(Type.WAY, this::selectWays, this::takeWays);
        }
        for (Copy copy : copies) copy.nodes = copy.nodeBuilder.build();
        if (copies.stream().anyMatch(copy -> copy.rules(Type.NODE) != 0 || !copy.nodes.isEmpty())) {
            each(Type.NODE, this::selectNodes, selected -> {
                for (int c = 0; c < copies.size(); c++) copies.get(c).writer.nodes(selected.byCopy().get(c));
            });
        }
        for (Copy copy : copies) copy.writer.finish();
    }

    private <T> void each(Type type, OsmPbfSections.Decoder<Selected<T>> decoder,
                          Consumer<Selected<T>> action) throws IOException {
        log.info("Reading the {}s", type.name().toLowerCase(Locale.ROOT));
        lastId = 0;
        file.each(type, decoder, selected -> {
            checkOrder(selected.firstId(), selected.lastId());
            action.accept(selected);
        });
    }

    /** The selection walks sorted IDs next to the file's, so a file in another order would lose objects silently. */
    private void checkOrder(long firstId, long blockLastId) {
        if (firstId <= lastId) throw new IllegalStateException("Not sorted by ID: " + firstId + " after " + lastId);
        lastId = blockLastId;
    }

    private void findRelations() throws IOException {
        List<long[]> links = new ArrayList<>();
        lastId = 0;
        file.each(Type.RELATION, this::links, found -> {
            checkOrder(found.firstId(), found.lastId());
            links.addAll(found.relationLinks());
            for (int c = 0; c < copies.size(); c++) copies.get(c).relations.addAll(found.matching().get(c));
        });
        // By relation, as the file is sorted
        long[] parents = links.stream().mapToLong(link -> link[0]).toArray();
        for (Copy copy : copies) {
            if (copy.rules(Type.RELATION) == 0 || !copy.followsRelations) continue;
            int matching = copy.relations.size();
            Deque<Long> open = new ArrayDeque<>(copy.relations);
            while (!open.isEmpty()) {
                long id = open.removeFirst();
                int at = Arrays.binarySearch(parents, id);
                if (at < 0) continue;
                for (long member : links.get(at)) {
                    if (member != id && copy.relations.add(member)) open.addLast(member);
                }
            }
            log.info("{} relations match, {} with the relations they refer to", matching, copy.relations.size());
        }
    }

    private RelationLinks links(OsmPbfBlock block) {
        OsmTagRules.InBlock blockRules = rules.new InBlock(block);
        List<List<Long>> matching = perCopy();
        List<long[]> relationLinks = new ArrayList<>();
        OsmTaggedObject relation = new OsmTaggedObject(block);
        IdOrder order = new IdOrder();
        block.each(Group.RELATION, message -> {
            relation.open(message);
            order.next(relation.id());
            int matched = relation.matching(blockRules);
            for (int c = 0; c < copies.size(); c++) {
                if ((matched & copies.get(c).rules(Type.RELATION)) != 0) matching.get(c).add(relation.id());
            }
            long[] link = relation.relationLink();
            if (link != null) relationLinks.add(link);
        });
        return new RelationLinks(order.first, order.last, matching, relationLinks);
    }

    private Selected<Relation> selectRelations(OsmPbfBlock block) {
        List<List<Relation>> selected = perCopy();
        OsmTaggedObject relation = new OsmTaggedObject(block);
        IdOrder order = new IdOrder();
        block.each(Group.RELATION, message -> {
            relation.open(message);
            order.next(relation.id());
            Relation whole = null;
            for (int c = 0; c < copies.size(); c++) {
                if (!copies.get(c).relations.contains(relation.id())) continue;
                if (whole == null) whole = relation.relation();
                selected.get(c).add(whole);
            }
        });
        return new Selected<>(order.first, order.last, selected);
    }

    private void takeRelations(Selected<Relation> selected) {
        for (int c = 0; c < copies.size(); c++) {
            Copy copy = copies.get(c);
            selected.byCopy().get(c).forEach(copy::keepMembers);
            copy.writer.relations(selected.byCopy().get(c));
        }
    }

    private Selected<Way> selectWays(OsmPbfBlock block) {
        OsmTagRules.InBlock blockRules = rules.new InBlock(block);
        List<List<Way>> selected = perCopy();
        OsmTaggedObject way = new OsmTaggedObject(block);
        IdOrder order = new IdOrder();
        block.each(Group.WAY, message -> {
            way.open(message);
            order.next(way.id());
            int matched = way.matching(blockRules);
            Way whole = null;
            for (int c = 0; c < copies.size(); c++) {
                boolean matches = (matched & copies.get(c).rules(Type.WAY)) != 0;
                if (!copies.get(c).ways.contains(way.id()) && !matches) continue;
                if (whole == null) whole = way.way();
                selected.get(c).add(whole);
            }
        });
        return new Selected<>(order.first, order.last, selected);
    }

    private void takeWays(Selected<Way> selected) {
        for (int c = 0; c < copies.size(); c++) {
            Copy copy = copies.get(c);
            for (Way way : selected.byCopy().get(c)) {
                for (long id : way.nodeIds()) copy.nodeBuilder.add(id);
            }
            copy.writer.ways(selected.byCopy().get(c));
        }
    }

    private Selected<Node> selectNodes(OsmPbfBlock block) {
        OsmTagRules.InBlock blockRules = rules.new InBlock(block);
        List<List<Node>> selected = perCopy();
        NodeColumns nodes = columns.get();
        IdOrder order = new IdOrder();
        block.each(Group.DENSE, dense -> {
            nodes.open(dense);
            for (int i = 0; i < nodes.count(); i++) order.next(nodes.id(i));
            for (int c = 0; c < copies.size(); c++) {
                nodes.want(copies.get(c).nodes, c);
                int nodeRules = blockRules.possible() & copies.get(c).rules(Type.NODE);
                if (nodeRules != 0) nodes.want(blockRules, nodeRules, c);
            }
            nodes.collect(block, selected);
        });
        return new Selected<>(order.first, order.last, selected);
    }

    private <T> List<List<T>> perCopy() {
        List<List<T>> lists = new ArrayList<>(copies.size());
        for (int c = 0; c < copies.size(); c++) lists.add(new ArrayList<>());
        return lists;
    }

    /** The first and last ID of a block, whose IDs must rise. */
    private static final class IdOrder {
        private long first, last;

        void next(long id) {
            if (id <= last) throw new IllegalStateException("Not sorted by ID: " + id + " after " + last);
            if (first == 0) first = id;
            last = id;
        }
    }
}
