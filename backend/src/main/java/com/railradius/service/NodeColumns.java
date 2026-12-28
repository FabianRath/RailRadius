package com.railradius.service;

import com.railradius.service.OsmObjects.Info;
import com.railradius.service.OsmObjects.Node;
import com.railradius.service.OsmObjects.Text;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The dense nodes of a block, whose data stands in columns: all IDs, all positions, all versions. IDs are always
 * read; the other columns only when a node of the block is wanted, and only up to the last one. Reused from block to
 * block, one per thread.
 */
final class NodeColumns {

    private static final int DENSE_ID = 1, DENSE_INFO = 5, DENSE_LAT = 8, DENSE_LON = 9, DENSE_KEYS_VALS = 10;
    private static final int INFO_VERSION = 1, INFO_TIMESTAMP = 2, INFO_CHANGESET = 3, INFO_USER_ID = 4, INFO_USER = 5;
    private static final int INFO_VISIBLE = 6;
    private static final Text[] NO_TAGS = {};

    private long[] ids = new long[OsmPbfEncoder.OBJECTS_PER_BLOCK];
    // By node, one bit per copy that wants it
    private int[] wanted = new int[OsmPbfEncoder.OBJECTS_PER_BLOCK];
    private int count;
    private int lastWanted;
    private final long[][] infoColumns = new long[INFO_USER + 1][0];
    private long[] lats = {}, lons = {};
    private final ProtobufCursor keysVals = new ProtobufCursor(), info = new ProtobufCursor();
    private final ProtobufCursor lat = new ProtobufCursor(), lon = new ProtobufCursor();
    private final ProtobufCursor idList = new ProtobufCursor(), column = new ProtobufCursor();

    void open(ProtobufCursor dense) {
        for (ProtobufCursor field : List.of(idList, keysVals, info, lat, lon)) field.close();
        while (dense.next()) {
            switch (dense.field()) {
                case DENSE_ID -> dense.open(idList);
                case DENSE_INFO -> dense.open(info);
                case DENSE_LAT -> dense.open(lat);
                case DENSE_LON -> dense.open(lon);
                case DENSE_KEYS_VALS -> dense.open(keysVals);
                default -> dense.skip();
            }
        }
        count = 0;
        long id = 0;
        while (idList.hasMore()) {
            if (count == ids.length) ids = Arrays.copyOf(ids, count * 2);
            id += idList.signedVarint();
            ids[count++] = id;
        }
        if (wanted.length < count) wanted = new int[ids.length]; else Arrays.fill(wanted, 0, count, 0);
        lastWanted = -1;
    }

    int count() {
        return count;
    }

    long id(int node) {
        return ids[node];
    }

    /** Marks the nodes with these IDs for a copy. */
    void want(IdSet set, int copy) {
        if (count == 0) return;
        int node = 0;
        for (int i = set.firstFrom(ids[0]); i < set.size() && set.get(i) <= ids[count - 1]; i++) {
            long id = set.get(i);
            while (ids[node] < id) node++;
            if (ids[node] == id) want(node, copy);
        }
    }

    /** Marks the nodes with a tag that one of the rules matches. */
    void want(OsmTagRules.InBlock blockRules, int rules, int copy) {
        for (int node = 0; keysVals.hasMore(); node++) {
            for (int key = (int) keysVals.varint(); key != 0; key = (int) keysVals.varint()) {
                if ((blockRules.matching(key, (int) keysVals.varint()) & rules) != 0) want(node, copy);
            }
        }
        keysVals.rewind();
    }

    /** Adds the wanted nodes with all their data to the copies' lists. */
    void collect(OsmPbfBlock block, List<List<Node>> selected) {
        if (lastWanted < 0) return;
        int read = lastWanted + 1;
        lats = signedSums(lat, lats, read);
        lons = signedSums(lon, lons, read);
        for (long[] column : infoColumns) Arrays.fill(column, 0);
        while (info.next()) {
            int field = info.field();
            switch (field) {
                case INFO_VERSION -> infoColumns[field] = plain(info.open(column), infoColumns[field], read);
                case INFO_TIMESTAMP, INFO_CHANGESET, INFO_USER_ID, INFO_USER ->
                        infoColumns[field] = signedSums(info.open(column), infoColumns[field], read);
                case INFO_VISIBLE -> {
                    info.open(column);
                    while (column.hasMore()) OsmPbfBlock.checkVisible(column.varint());
                }
                default -> info.skip();
            }
        }
        for (int field = INFO_VERSION; field <= INFO_USER; field++) {
            if (infoColumns[field].length < read) infoColumns[field] = new long[read];
        }
        for (int i = 0; i < read; i++) {
            if (wanted[i] == 0) {
                skipTags();
                continue;
            }
            Info nodeInfo = new Info((int) infoColumns[INFO_VERSION][i],
                    block.seconds(infoColumns[INFO_TIMESTAMP][i]), infoColumns[INFO_CHANGESET][i],
                    (int) infoColumns[INFO_USER_ID][i], block.text((int) infoColumns[INFO_USER][i]));
            Node node = new Node(ids[i], nodeInfo, block.latE7(lats[i]), block.lonE7(lons[i]), tags(block));
            for (int c = 0; c < selected.size(); c++) {
                if ((wanted[i] & 1 << c) != 0) selected.get(c).add(node);
            }
        }
    }

    private void want(int node, int copy) {
        wanted[node] |= 1 << copy;
        lastWanted = Math.max(lastWanted, node);
    }

    private void skipTags() {
        while (keysVals.hasMore() && keysVals.varint() != 0) keysVals.varint();
    }

    /** The next node's tags; a block without any tags may leave the list out. */
    private Text[] tags(OsmPbfBlock block) {
        if (!keysVals.hasMore()) return NO_TAGS;
        int key = (int) keysVals.varint();
        if (key == 0) return NO_TAGS;
        List<Text> tags = new ArrayList<>();
        for (; key != 0; key = (int) keysVals.varint()) {
            tags.add(block.text(key));
            tags.add(block.text((int) keysVals.varint()));
        }
        return tags.toArray(Text[]::new);
    }

    private static long[] signedSums(ProtobufCursor packed, long[] reused, int read) {
        long[] values = reused.length < read ? new long[Math.max(read, OsmPbfEncoder.OBJECTS_PER_BLOCK)] : reused;
        long sum = 0;
        for (int i = 0; i < read && packed.hasMore(); i++) {
            sum += packed.signedVarint();
            values[i] = sum;
        }
        return values;
    }

    private static long[] plain(ProtobufCursor packed, long[] reused, int read) {
        long[] values = reused.length < read ? new long[Math.max(read, OsmPbfEncoder.OBJECTS_PER_BLOCK)] : reused;
        for (int i = 0; i < read && packed.hasMore(); i++) values[i] = packed.varint();
        return values;
    }
}
