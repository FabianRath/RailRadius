package com.railradius.service;

import com.railradius.service.OsmObjects.Info;
import com.railradius.service.OsmObjects.Node;
import com.railradius.service.OsmObjects.Text;
import com.railradius.service.OsmPbfFormat.Dense;
import com.railradius.service.OsmPbfFormat.InfoField;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The dense nodes of a block, whose data stands in columns: all IDs, all positions, all versions. IDs are always
 * read; the other columns only when a node of the block is wanted, and only up to the last one. Reused from block to
 * block, one per thread.
 */
final class NodeColumns {

    private static final Text[] NO_TAGS = {};

    private long[] ids = new long[OsmPbfEncoder.OBJECTS_PER_BLOCK];
    // By node, one bit per copy that wants it
    private int[] wanted = new int[OsmPbfEncoder.OBJECTS_PER_BLOCK];
    private int count;
    private int lastWanted;
    private final long[][] infoColumns = new long[InfoField.USER + 1][0];
    private long[] lats = {}, lons = {};
    private final ProtobufCursor keysVals = new ProtobufCursor(), info = new ProtobufCursor();
    private final ProtobufCursor lat = new ProtobufCursor(), lon = new ProtobufCursor();
    private final ProtobufCursor idList = new ProtobufCursor(), column = new ProtobufCursor();

    void open(ProtobufCursor dense) {
        for (ProtobufCursor field : List.of(idList, keysVals, info, lat, lon)) field.close();
        while (dense.next()) {
            switch (dense.field()) {
                case Dense.ID -> dense.open(idList);
                case Dense.INFO -> dense.open(info);
                case Dense.LAT -> dense.open(lat);
                case Dense.LON -> dense.open(lon);
                case Dense.KEYS_VALS -> dense.open(keysVals);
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
                case InfoField.VERSION -> infoColumns[field] = plain(info.open(column), infoColumns[field], read);
                case InfoField.TIMESTAMP, InfoField.CHANGESET, InfoField.USER_ID, InfoField.USER ->
                        infoColumns[field] = signedSums(info.open(column), infoColumns[field], read);
                case InfoField.VISIBLE -> {
                    info.open(column);
                    while (column.hasMore()) OsmPbfBlock.checkVisible(column.varint());
                }
                default -> info.skip();
            }
        }
        for (int field = InfoField.VERSION; field <= InfoField.USER; field++) {
            if (infoColumns[field].length < read) infoColumns[field] = new long[read];
        }
        for (int i = 0; i < read; i++) {
            if (wanted[i] == 0) {
                skipTags();
                continue;
            }
            Info nodeInfo = new Info((int) infoColumns[InfoField.VERSION][i],
                    block.seconds(infoColumns[InfoField.TIMESTAMP][i]), infoColumns[InfoField.CHANGESET][i],
                    (int) infoColumns[InfoField.USER_ID][i], block.text((int) infoColumns[InfoField.USER][i]));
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
