package com.railradius.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * One primitive block: its string table, position offsets and groups, read before the groups are visited. Its
 * strings are decoded once, as tags repeat. Read once and by one thread.
 */
record OsmPbfBlock(byte[][] strings, String[] decoded, List<ProtobufCursor> groups, long granularityNanodeg,
                   long latOffsetNanodeg, long lonOffsetNanodeg) {

    /** The types of entity a file holds, in the order a sorted file has them. */
    enum Entity { NODE, WAY, RELATION }

    static final int GROUP_DENSE = 2, GROUP_WAY = 3, GROUP_RELATION = 4;
    // Block fields of the OSM PBF format (osmformat.proto)
    private static final int BLOCK_STRINGS = 1, BLOCK_GROUP = 2, BLOCK_GRANULARITY = 17;
    private static final int BLOCK_LAT_OFFSET = 19, BLOCK_LON_OFFSET = 20;
    private static final int STRING = 1;
    private static final int DEFAULT_GRANULARITY_NANODEG = 100;
    private static final int NANODEG_PER_E7 = 100;

    static OsmPbfBlock parse(byte[] data) {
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
        return new OsmPbfBlock(strings.toArray(byte[][]::new), new String[strings.size()], groups, granularity,
                latOffset, lonOffset);
    }

    int indexOf(byte[] string) {
        for (int i = 0; i < strings.length; i++) {
            if (Arrays.equals(strings[i], string)) return i;
        }
        return -1;
    }

    String string(long index) {
        int i = (int) index;
        if (decoded[i] == null) decoded[i] = new String(strings[i], StandardCharsets.UTF_8);
        return decoded[i];
    }

    Map<String, String> tags(long[] keys, long[] values) {
        Map<String, String> tags = new HashMap<>();
        for (int i = 0; i < keys.length; i++) tags.put(string(keys[i]), string(values[i]));
        return tags;
    }

    /** Every entity of this field of a group. */
    void each(int groupField, Consumer<ProtobufCursor> action) {
        for (ProtobufCursor group : groups) {
            while (group.next()) {
                if (group.field() == groupField) action.accept(group.message()); else group.skip();
            }
        }
    }

    /** The type of each group's entities, in order: a group holds one type. */
    List<Entity> entities() {
        List<Entity> entities = new ArrayList<>();
        for (ProtobufCursor group : groups) {
            if (!group.next()) continue;
            switch (group.field()) {
                case GROUP_WAY -> entities.add(Entity.WAY);
                case GROUP_RELATION -> entities.add(Entity.RELATION);
                default -> entities.add(Entity.NODE);
            }
        }
        return entities;
    }

    int e7(long coded, long offsetNanodeg) {
        return (int) ((offsetNanodeg + granularityNanodeg * coded) / NANODEG_PER_E7);
    }
}
