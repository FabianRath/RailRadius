package com.railradius.service;

import com.railradius.service.OsmObjects.Info;
import com.railradius.service.OsmObjects.Text;

import java.io.IOException;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * One block of an .osm.pbf file, inflated into arrays that the next block reuses: a planet has 50,000 blocks of
 * several MB. One per thread.
 */
final class OsmPbfBlock {

    static final int GROUP_NODE = 1, GROUP_DENSE = 2, GROUP_WAY = 3, GROUP_RELATION = 4;

    private static final int BLOB_RAW = 1, BLOB_RAW_SIZE = 2, BLOB_ZLIB = 3;
    private static final int BLOCK_STRINGS = 1, BLOCK_GROUP = 2, BLOCK_GRANULARITY = 17;
    private static final int BLOCK_DATE_GRANULARITY = 18, BLOCK_LAT_OFFSET = 19, BLOCK_LON_OFFSET = 20;
    private static final int STRING = 1;
    private static final int INFO_VERSION = 1, INFO_TIMESTAMP = 2, INFO_CHANGESET = 3, INFO_USER_ID = 4, INFO_USER = 5;
    private static final int INFO_VISIBLE = 6;
    private static final int NANODEG_PER_E7 = 100, MS_PER_SECOND = 1000;
    private static final Text NO_TEXT = new Text(new byte[0]);

    private final Inflater inflater = new Inflater();
    private byte[] data = {};
    private int size;
    private int[] stringEnds = new int[1 << 12];
    private int[] stringStarts = new int[1 << 12];
    private Text[] texts = new Text[1 << 12];
    private int stringCount;
    private int[] groupStarts = new int[4];
    private int[] groupEnds = new int[4];
    private int groupCount;
    private long granularity, dateGranularity, latOffset, lonOffset;

    /** The content of one blob on its own, such as the file's header. */
    static byte[] inflated(byte[] blob) throws IOException {
        OsmPbfBlock block = new OsmPbfBlock();
        try {
            block.inflate(blob, 0, blob.length);
            return Arrays.copyOf(block.data, block.size);
        } finally {
            block.inflater.end();
        }
    }

    /** Reads the blob at this place of the file's bytes. */
    void read(byte[] file, int start, int length) throws IOException {
        inflate(file, start, length);
        stringCount = 0;
        groupCount = 0;
        granularity = NANODEG_PER_E7;
        dateGranularity = MS_PER_SECOND;
        latOffset = 0;
        lonOffset = 0;
        ProtobufCursor block = new ProtobufCursor().at(data, 0, size), nested = new ProtobufCursor();
        while (block.next()) {
            switch (block.field()) {
                case BLOCK_STRINGS -> strings(block.open(nested));
                case BLOCK_GROUP -> addGroup(block.open(nested));
                case BLOCK_GRANULARITY -> granularity = block.varint();
                case BLOCK_DATE_GRANULARITY -> dateGranularity = block.varint();
                case BLOCK_LAT_OFFSET -> latOffset = block.varint();
                case BLOCK_LON_OFFSET -> lonOffset = block.varint();
                default -> block.skip();
            }
        }
        if (texts.length < stringCount) texts = new Text[stringStarts.length]; else Arrays.fill(texts, null);
    }

    int stringCount() {
        return stringCount;
    }

    boolean stringEquals(int index, byte[] text) {
        return stringEnds[index] - stringStarts[index] == text.length
                && Arrays.equals(data, stringStarts[index], stringEnds[index], text, 0, text.length);
    }

    Text text(int index) {
        Text text = texts[index];
        if (text == null) {
            text = new Text(Arrays.copyOfRange(data, stringStarts[index], stringEnds[index]));
            texts[index] = text;
        }
        return text;
    }

    int groupCount() {
        return groupCount;
    }

    ProtobufCursor group(int index, ProtobufCursor cursor) {
        return cursor.at(data, groupStarts[index], groupEnds[index]);
    }

    /** Hands over the messages in the block's groups, each in the same cursor. All must be of this kind. */
    void each(int groupField, Consumer<ProtobufCursor> action) {
        ProtobufCursor group = new ProtobufCursor(), message = new ProtobufCursor();
        for (int g = 0; g < groupCount; g++) {
            group(g, group);
            while (group.next()) {
                if (group.field() != groupField) {
                    throw new IllegalStateException("Objects of kind " + group.field() + " among kind " + groupField
                            + ": mixed types, or nodes that are not in the dense form");
                }
                action.accept(group.open(message));
            }
        }
    }

    /** Like {@link #each}, but steps over messages of other kinds: for a file whose blocks may mix them. */
    void eachAmongOthers(int groupField, Consumer<ProtobufCursor> action) {
        ProtobufCursor group = new ProtobufCursor(), message = new ProtobufCursor();
        for (int g = 0; g < groupCount; g++) {
            group(g, group);
            while (group.next()) {
                if (group.field() == groupField) action.accept(group.open(message)); else group.skip();
            }
        }
    }

    long latE7(long coded) {
        return (latOffset + granularity * coded) / NANODEG_PER_E7;
    }

    long lonE7(long coded) {
        return (lonOffset + granularity * coded) / NANODEG_PER_E7;
    }

    long seconds(long codedTimestamp) {
        return codedTimestamp * dateGranularity / MS_PER_SECOND;
    }

    /** The info message of a way or relation. */
    Info info(ProtobufCursor message) {
        int version = 0, userId = 0;
        long timestamp = 0, changeset = 0;
        Text user = NO_TEXT;
        while (message.next()) {
            switch (message.field()) {
                case INFO_VERSION -> version = (int) message.varint();
                case INFO_TIMESTAMP -> timestamp = seconds(message.varint());
                case INFO_CHANGESET -> changeset = message.varint();
                case INFO_USER_ID -> userId = (int) message.varint();
                case INFO_USER -> user = text((int) message.varint());
                case INFO_VISIBLE -> checkVisible(message.varint());
                default -> message.skip();
            }
        }
        return new Info(version, timestamp, changeset, userId, user);
    }

    /** Only history files hold deleted objects, and those are refused. */
    static void checkVisible(long visible) {
        if (visible == 0) throw new IllegalStateException("A deleted object in a file that is no history");
    }

    private void strings(ProtobufCursor table) {
        ProtobufCursor string = new ProtobufCursor();
        while (table.next()) {
            if (table.field() != STRING) {
                table.skip();
                continue;
            }
            if (stringCount == stringStarts.length) {
                stringStarts = Arrays.copyOf(stringStarts, stringCount * 2);
                stringEnds = Arrays.copyOf(stringEnds, stringCount * 2);
            }
            table.open(string);
            stringStarts[stringCount] = string.start();
            stringEnds[stringCount++] = string.end();
        }
    }

    private void addGroup(ProtobufCursor group) {
        if (groupCount == groupStarts.length) {
            groupStarts = Arrays.copyOf(groupStarts, groupCount * 2);
            groupEnds = Arrays.copyOf(groupEnds, groupCount * 2);
        }
        groupStarts[groupCount] = group.start();
        groupEnds[groupCount++] = group.end();
    }

    private void inflate(byte[] file, int start, int length) throws IOException {
        byte[] content = data;
        data = file;
        ProtobufCursor blob = new ProtobufCursor().at(file, start, start + length), bytes = new ProtobufCursor();
        int rawSize = -1, zlibStart = -1, zlibEnd = -1;
        while (blob.next()) {
            switch (blob.field()) {
                case BLOB_RAW_SIZE -> rawSize = (int) blob.varint();
                case BLOB_ZLIB -> {
                    blob.open(bytes);
                    zlibStart = bytes.start();
                    zlibEnd = bytes.end();
                }
                case BLOB_RAW -> {
                    blob.open(bytes);
                    size = bytes.end() - bytes.start();
                    data = content.length < size ? new byte[size] : content;
                    System.arraycopy(file, bytes.start(), data, 0, size);
                    return;
                }
                default -> blob.skip();
            }
        }
        if (zlibStart < 0 || rawSize < 0) throw new IOException("A block is neither raw nor zlib-compressed");
        data = content.length < rawSize ? new byte[rawSize] : content;
        size = rawSize;
        inflater.reset();
        inflater.setInput(file, zlibStart, zlibEnd - zlibStart);
        try {
            int inflated = inflater.inflate(data, 0, rawSize);
            // The checksum follows the last byte: one more call makes zlib compare it
            if (!inflater.finished()) inflater.inflate(new byte[1]);
            if (inflated != rawSize || !inflater.finished()) {
                throw new IOException("A block inflates to " + inflated + " of " + rawSize + " bytes");
            }
        } catch (DataFormatException e) {
            throw new IOException("A block is no valid zlib data", e);
        }
    }
}
