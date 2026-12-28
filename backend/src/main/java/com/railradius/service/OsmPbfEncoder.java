package com.railradius.service;

import com.railradius.service.OsmObjects.Info;
import com.railradius.service.OsmObjects.Node;
import com.railradius.service.OsmObjects.Relation;
import com.railradius.service.OsmObjects.Text;
import com.railradius.service.OsmObjects.Way;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;

/**
 * Turns up to {@link #OBJECTS_PER_BLOCK} objects of one type into one compressed blob of an .osm.pbf file. Block
 * size, field order, order of the string table and compression are those of libosmium's writer (2.23.1,
 * pbf_output_format.hpp), so the same objects give the same bytes as osmium-tool.
 */
final class OsmPbfEncoder {

    static final int OBJECTS_PER_BLOCK = 8000;

    static final String HEADER_BLOB = "OSMHeader", DATA_BLOB = "OSMData";
    // The format's limit is 32 MiB; libosmium would start a new block at 95 % of it, which 8000 objects never reach
    private static final int MAX_BLOCK_BYTES = 30 << 20;
    private static final int DEFLATE_MARGIN_BYTES = 1024;

    private static final int HEADER_TYPE = 1, HEADER_DATA_SIZE = 3;
    private static final int BLOB_RAW_SIZE = 2, BLOB_ZLIB = 3;
    private static final int BLOCK_STRINGS = 1, BLOCK_GROUP = 2, STRING = 1;
    private static final int GROUP_DENSE = 2, GROUP_WAY = 3, GROUP_RELATION = 4;
    private static final int DENSE_ID = 1, DENSE_INFO = 5, DENSE_LAT = 8, DENSE_LON = 9, DENSE_KEYS_VALS = 10;
    private static final int INFO_VERSION = 1, INFO_TIMESTAMP = 2, INFO_CHANGESET = 3, INFO_USER_ID = 4, INFO_USER = 5;
    private static final int OBJECT_ID = 1, OBJECT_KEYS = 2, OBJECT_VALUES = 3, OBJECT_INFO = 4;
    private static final int WAY_REFS = 8;
    private static final int RELATION_ROLES = 8, RELATION_MEMBER_IDS = 9, RELATION_MEMBER_TYPES = 10;

    private final Map<Text, Integer> stringIndices = new HashMap<>();
    private final List<Text> strings = new ArrayList<>();

    private OsmPbfEncoder() {
        strings.add(new Text(new byte[0]));
    }

    static byte[] nodes(List<Node> nodes) {
        OsmPbfEncoder encoder = new OsmPbfEncoder();
        ProtobufWriter group = new ProtobufWriter();
        group.messageField(GROUP_DENSE, encoder.dense(nodes));
        return encoder.dataBlob(group);
    }

    static byte[] ways(List<Way> ways) {
        OsmPbfEncoder encoder = new OsmPbfEncoder();
        ProtobufWriter group = new ProtobufWriter();
        for (Way way : ways) {
            ProtobufWriter message = encoder.object(way.id(), way.tags(), way.info());
            message.packedField(WAY_REFS, deltas(way.nodeIds()));
            group.messageField(GROUP_WAY, message);
        }
        return encoder.dataBlob(group);
    }

    static byte[] relations(List<Relation> relations) {
        OsmPbfEncoder encoder = new OsmPbfEncoder();
        ProtobufWriter group = new ProtobufWriter();
        for (Relation relation : relations) {
            ProtobufWriter message = encoder.object(relation.id(), relation.tags(), relation.info());
            ProtobufWriter roles = new ProtobufWriter(), types = new ProtobufWriter();
            for (Text role : relation.roles()) roles.varint(encoder.index(role));
            for (int type : relation.memberTypes()) types.varint(type);
            message.packedField(RELATION_ROLES, roles);
            message.packedField(RELATION_MEMBER_IDS, deltas(relation.memberIds()));
            message.packedField(RELATION_MEMBER_TYPES, types);
            group.messageField(GROUP_RELATION, message);
        }
        return encoder.dataBlob(group);
    }

    /** Length, header and compressed content of a blob, as they stand in the file. */
    static byte[] blob(String type, byte[] content) {
        if (content.length > MAX_BLOCK_BYTES) {
            throw new IllegalStateException("A block of " + content.length + " bytes");
        }
        byte[] compressed = new byte[content.length + content.length / 1000 + DEFLATE_MARGIN_BYTES];
        int compressedSize;
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(content);
            deflater.finish();
            compressedSize = deflater.deflate(compressed);
            if (!deflater.finished()) throw new IllegalStateException("Compressed block larger than its content");
        } finally {
            deflater.end();
        }
        ProtobufWriter blob = new ProtobufWriter();
        blob.varintField(BLOB_RAW_SIZE, content.length);
        blob.bytesField(BLOB_ZLIB, compressed, compressedSize);
        ProtobufWriter header = new ProtobufWriter();
        header.bytesField(HEADER_TYPE, type.getBytes(StandardCharsets.US_ASCII));
        header.varintField(HEADER_DATA_SIZE, blob.size());
        return ByteBuffer.allocate(Integer.BYTES + header.size() + blob.size())
                .putInt(header.size()).put(header.toBytes()).put(blob.toBytes()).array();
    }

    private ProtobufWriter dense(List<Node> nodes) {
        ProtobufWriter ids = new ProtobufWriter(), lats = new ProtobufWriter(), lons = new ProtobufWriter();
        ProtobufWriter versions = new ProtobufWriter(), timestamps = new ProtobufWriter();
        ProtobufWriter changesets = new ProtobufWriter(), userIds = new ProtobufWriter(), users = new ProtobufWriter();
        ProtobufWriter keysVals = new ProtobufWriter();
        Info noInfo = new Info(0, 0, 0, 0, null);
        Node last = new Node(0, noInfo, 0, 0, null);
        int lastUser = 0;
        for (Node node : nodes) {
            Info info = node.info(), lastInfo = last.info();
            int user = index(info.user());
            ids.signedVarint(node.id() - last.id());
            versions.varint(info.version());
            timestamps.signedVarint(info.timestampSeconds() - lastInfo.timestampSeconds());
            changesets.signedVarint(info.changeset() - lastInfo.changeset());
            userIds.signedVarint(info.userId() - lastInfo.userId());
            users.signedVarint(user - lastUser);
            lats.signedVarint(node.latE7() - last.latE7());
            lons.signedVarint(node.lonE7() - last.lonE7());
            for (Text tag : node.tags()) keysVals.varint(index(tag));
            keysVals.varint(0);
            last = node;
            lastUser = user;
        }
        ProtobufWriter info = new ProtobufWriter();
        info.packedField(INFO_VERSION, versions);
        info.packedField(INFO_TIMESTAMP, timestamps);
        info.packedField(INFO_CHANGESET, changesets);
        info.packedField(INFO_USER_ID, userIds);
        info.packedField(INFO_USER, users);
        ProtobufWriter dense = new ProtobufWriter();
        dense.packedField(DENSE_ID, ids);
        dense.messageField(DENSE_INFO, info);
        dense.packedField(DENSE_LAT, lats);
        dense.packedField(DENSE_LON, lons);
        dense.packedField(DENSE_KEYS_VALS, keysVals);
        return dense;
    }

    /** What ways and relations have in common: ID, tags and info. */
    private ProtobufWriter object(long id, Text[] tags, Info info) {
        ProtobufWriter keys = new ProtobufWriter(), values = new ProtobufWriter();
        // All keys enter the string table before the first value
        for (int i = 0; i < tags.length; i += 2) keys.varint(index(tags[i]));
        for (int i = 1; i < tags.length; i += 2) values.varint(index(tags[i]));
        ProtobufWriter infoMessage = new ProtobufWriter();
        infoMessage.varintField(INFO_VERSION, info.version());
        infoMessage.varintField(INFO_TIMESTAMP, info.timestampSeconds());
        infoMessage.varintField(INFO_CHANGESET, info.changeset());
        infoMessage.varintField(INFO_USER_ID, info.userId());
        infoMessage.varintField(INFO_USER, index(info.user()));
        ProtobufWriter message = new ProtobufWriter();
        message.varintField(OBJECT_ID, id);
        message.packedField(OBJECT_KEYS, keys);
        message.packedField(OBJECT_VALUES, values);
        message.messageField(OBJECT_INFO, infoMessage);
        return message;
    }

    private static ProtobufWriter deltas(long[] ids) {
        ProtobufWriter packed = new ProtobufWriter();
        long last = 0;
        for (long id : ids) {
            packed.signedVarint(id - last);
            last = id;
        }
        return packed;
    }

    /** An empty string gets an entry of its own next to the reserved one at 0, as in libosmium. */
    private int index(Text string) {
        Integer known = stringIndices.putIfAbsent(string, strings.size());
        if (known != null) return known;
        strings.add(string);
        return strings.size() - 1;
    }

    private byte[] dataBlob(ProtobufWriter group) {
        ProtobufWriter table = new ProtobufWriter();
        for (Text string : strings) table.bytesField(STRING, string.bytes());
        ProtobufWriter block = new ProtobufWriter();
        block.messageField(BLOCK_STRINGS, table);
        block.messageField(BLOCK_GROUP, group);
        return blob(DATA_BLOB, block.toBytes());
    }
}
