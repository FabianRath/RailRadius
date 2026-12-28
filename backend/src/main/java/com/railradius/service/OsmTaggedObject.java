package com.railradius.service;

import com.railradius.service.OsmObjects.Relation;
import com.railradius.service.OsmObjects.Text;
import com.railradius.service.OsmObjects.Way;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A way or relation of a block: where its fields lie, decoded only when asked for, as few objects of a block are
 * wanted. Reused from object to object.
 */
final class OsmTaggedObject {

    private static final int ID = 1, KEYS = 2, VALUES = 3, INFO = 4;
    private static final int WAY_NODES_OR_ROLES = 8, MEMBER_IDS = 9, MEMBER_TYPES = 10;
    static final int MEMBER_NODE = 0, MEMBER_WAY = 1, MEMBER_RELATION = 2;

    private final OsmPbfBlock block;
    private long id;
    private final ProtobufCursor keys = new ProtobufCursor(), values = new ProtobufCursor();
    private final ProtobufCursor info = new ProtobufCursor(), nodesOrRoles = new ProtobufCursor();
    private final ProtobufCursor memberIds = new ProtobufCursor(), memberTypes = new ProtobufCursor();
    private final ProtobufCursor[] fields = {keys, values, info, nodesOrRoles, memberIds, memberTypes};

    OsmTaggedObject(OsmPbfBlock block) {
        this.block = block;
    }

    /** Moves on to the object of this message. */
    void open(ProtobufCursor message) {
        id = 0;
        for (ProtobufCursor field : fields) field.close();
        while (message.next()) {
            switch (message.field()) {
                case ID -> id = message.varint();
                case KEYS -> message.open(keys);
                case VALUES -> message.open(values);
                case INFO -> message.open(info);
                case WAY_NODES_OR_ROLES -> message.open(nodesOrRoles);
                case MEMBER_IDS -> message.open(memberIds);
                case MEMBER_TYPES -> message.open(memberTypes);
                default -> message.skip();
            }
        }
    }

    long id() {
        return id;
    }

    /** The rules one of its tags matches. */
    int matching(OsmTagRules.InBlock rules) {
        if (rules.possible() == 0) return 0;
        int matched = 0;
        while (keys.hasMore()) matched |= rules.matching((int) keys.varint(), (int) values.varint());
        keys.rewind();
        values.rewind();
        return matched;
    }

    Way way() {
        return new Way(id, block.info(info), tags(), numbers(nodesOrRoles, true));
    }

    Relation relation() {
        Text[] roles = Arrays.stream(numbers(nodesOrRoles, false)).mapToObj(role -> block.text((int) role))
                .toArray(Text[]::new);
        int[] types = Arrays.stream(numbers(memberTypes, false)).mapToInt(type -> (int) type).toArray();
        return new Relation(id, block.info(info), tags(), roles, numbers(memberIds, true), types);
    }

    /** This relation's ID, then those of its members that are relations; null when there are none. */
    long[] relationLink() {
        long[] link = null;
        long memberId = 0;
        while (memberTypes.hasMore()) {
            memberId += memberIds.signedVarint();
            if (memberTypes.varint() != MEMBER_RELATION) continue;
            if (memberId < 0) throw new IllegalStateException("A relation with a negative member: " + id);
            link = link == null ? new long[] {id, memberId} : Arrays.copyOf(link, link.length + 1);
            link[link.length - 1] = memberId;
        }
        return link;
    }

    private Text[] tags() {
        List<Text> tags = new ArrayList<>();
        while (keys.hasMore()) {
            tags.add(block.text((int) keys.varint()));
            tags.add(block.text((int) values.varint()));
        }
        return tags.toArray(Text[]::new);
    }

    /** A packed list; delta-coded ones are signed and each value adds to the one before. */
    private static long[] numbers(ProtobufCursor packed, boolean deltaCoded) {
        long[] values = new long[16];
        int count = 0;
        long previous = 0;
        while (packed.hasMore()) {
            if (count == values.length) values = Arrays.copyOf(values, count * 2);
            previous = deltaCoded ? previous + packed.signedVarint() : packed.varint();
            values[count++] = previous;
        }
        return Arrays.copyOf(values, count);
    }
}
