package com.railradius.service;

import com.railradius.service.OsmObjects.Info;
import com.railradius.service.OsmObjects.Node;
import com.railradius.service.OsmObjects.Relation;
import com.railradius.service.OsmObjects.Text;
import com.railradius.service.OsmObjects.Way;
import com.railradius.service.OsmPbfFormat.Blob;
import com.railradius.service.OsmPbfFormat.BlobHeader;
import com.railradius.service.OsmPbfFormat.Block;
import com.railradius.service.OsmPbfFormat.Dense;
import com.railradius.service.OsmPbfFormat.Element;
import com.railradius.service.OsmPbfFormat.Group;
import com.railradius.service.OsmPbfFormat.InfoField;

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

    // The format's limit is 32 MiB; libosmium would start a new block at 95 % of it, which 8000 objects never reach
    private static final int MAX_BLOCK_BYTES = 30 << 20;
    private static final int DEFLATE_MARGIN_BYTES = 1024;

    private final Map<Text, Integer> stringIndices = new HashMap<>();
    private final List<Text> strings = new ArrayList<>();

    private OsmPbfEncoder() {
        strings.add(new Text(new byte[0]));
    }

    static byte[] nodes(List<Node> nodes) {
        OsmPbfEncoder encoder = new OsmPbfEncoder();
        ProtobufWriter group = new ProtobufWriter();
        group.messageField(Group.DENSE, encoder.dense(nodes));
        return encoder.dataBlob(group);
    }

    static byte[] ways(List<Way> ways) {
        OsmPbfEncoder encoder = new OsmPbfEncoder();
        ProtobufWriter group = new ProtobufWriter();
        for (Way way : ways) {
            ProtobufWriter message = encoder.object(way.id(), way.tags(), way.info());
            message.packedField(Element.WAY_NODES, deltas(way.nodeIds()));
            group.messageField(Group.WAY, message);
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
            message.packedField(Element.ROLES, roles);
            message.packedField(Element.MEMBER_IDS, deltas(relation.memberIds()));
            message.packedField(Element.MEMBER_TYPES, types);
            group.messageField(Group.RELATION, message);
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
        blob.varintField(Blob.RAW_SIZE, content.length);
        blob.bytesField(Blob.ZLIB, compressed, compressedSize);
        ProtobufWriter header = new ProtobufWriter();
        header.bytesField(BlobHeader.TYPE, type.getBytes(StandardCharsets.US_ASCII));
        header.varintField(BlobHeader.DATA_SIZE, blob.size());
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
        info.packedField(InfoField.VERSION, versions);
        info.packedField(InfoField.TIMESTAMP, timestamps);
        info.packedField(InfoField.CHANGESET, changesets);
        info.packedField(InfoField.USER_ID, userIds);
        info.packedField(InfoField.USER, users);
        ProtobufWriter dense = new ProtobufWriter();
        dense.packedField(Dense.ID, ids);
        dense.messageField(Dense.INFO, info);
        dense.packedField(Dense.LAT, lats);
        dense.packedField(Dense.LON, lons);
        dense.packedField(Dense.KEYS_VALS, keysVals);
        return dense;
    }

    /** What ways and relations have in common: ID, tags and info. */
    private ProtobufWriter object(long id, Text[] tags, Info info) {
        ProtobufWriter keys = new ProtobufWriter(), values = new ProtobufWriter();
        // All keys enter the string table before the first value
        for (int i = 0; i < tags.length; i += 2) keys.varint(index(tags[i]));
        for (int i = 1; i < tags.length; i += 2) values.varint(index(tags[i]));
        ProtobufWriter infoMessage = new ProtobufWriter();
        infoMessage.varintField(InfoField.VERSION, info.version());
        infoMessage.varintField(InfoField.TIMESTAMP, info.timestampSeconds());
        infoMessage.varintField(InfoField.CHANGESET, info.changeset());
        infoMessage.varintField(InfoField.USER_ID, info.userId());
        infoMessage.varintField(InfoField.USER, index(info.user()));
        ProtobufWriter message = new ProtobufWriter();
        message.varintField(Element.ID, id);
        message.packedField(Element.KEYS, keys);
        message.packedField(Element.VALUES, values);
        message.messageField(Element.INFO, infoMessage);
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
        for (Text string : strings) table.bytesField(Block.STRING, string.bytes());
        ProtobufWriter block = new ProtobufWriter();
        block.messageField(Block.STRINGS, table);
        block.messageField(Block.GROUP, group);
        return blob(OsmPbfFormat.DATA_BLOB, block.toBytes());
    }
}
