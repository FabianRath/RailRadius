package com.railradius.service;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;

/**
 * Writes small .osm.pbf files for the tests, in the OSM PBF format (fileformat.proto, osmformat.proto): blobs of a
 * header and a raw or zlib-compressed data block, each block a string table and groups of dense nodes, ways or
 * relations. Built in the tests instead of committed as binary fixtures, so what a file holds is readable next to its
 * test.
 */
final class OsmPbfTestFiles {

    static final String HEADER_BLOB = "OSMHeader", DATA_BLOB = "OSMData";

    private OsmPbfTestFiles() {
    }

    static Path write(Path path, byte[]... blobs) throws IOException {
        Files.write(path, concat(blobs));
        return path;
    }

    /** The content of a header blob that says the file is sorted: nodes, then ways, then relations. */
    static byte[] sortedHeader() {
        return bytesField(5, "Sort.Type_then_ID".getBytes(StandardCharsets.UTF_8));
    }

    /** A primitive block; strings[0] is empty by the format's convention, groups as {@link #dense}/{@link #way}/{@link #relation}. */
    static byte[] block(List<String> strings, byte[]... groups) {
        byte[] table = concat(strings.stream().map(s -> bytesField(1, s.getBytes(StandardCharsets.UTF_8)))
                .toArray(byte[][]::new));
        byte[][] fields = new byte[groups.length + 1][];
        fields[0] = bytesField(1, table);
        for (int i = 0; i < groups.length; i++) fields[i + 1] = bytesField(2, groups[i]);
        return concat(fields);
    }

    /** Dense nodes, one group entry; positions in 1e-7 degrees at the default granularity. */
    static byte[] dense(long[] ids, long[] latsE7, long[] lonsE7) {
        return bytesField(2, concat(bytesField(1, deltas(ids)), bytesField(8, deltas(latsE7)),
                bytesField(9, deltas(lonsE7))));
    }

    /**
     * Dense nodes with tags: keysVals holds each node's key and value indices into the block's string table, then a 0,
     * as the format does.
     */
    static byte[] dense(long[] ids, long[] latsE7, long[] lonsE7, int[] keysVals) {
        return bytesField(2, concat(bytesField(1, deltas(ids)), bytesField(8, deltas(latsE7)),
                bytesField(9, deltas(lonsE7)), bytesField(10, packed(keysVals))));
    }

    /** A way, one group entry; keys and values are indices into the block's string table. */
    static byte[] way(long id, int key, int value, long... refs) {
        return way(id, new int[] {key}, new int[] {value}, refs);
    }

    static byte[] way(long id, int[] keys, int[] values, long... refs) {
        return bytesField(3, concat(varintField(1, id), bytesField(2, packed(keys)), bytesField(3, packed(values)),
                bytesField(8, deltas(refs))));
    }

    /**
     * A relation, one group entry; keys, values and roles are indices into the block's string table, member types 0
     * for a node, 1 for a way and 2 for a relation.
     */
    static byte[] relation(long id, int[] keys, int[] values, int[] roles, long[] memberIds, int[] memberTypes) {
        return bytesField(4, concat(varintField(1, id), bytesField(2, packed(keys)), bytesField(3, packed(values)),
                bytesField(8, packed(roles)), bytesField(9, deltas(memberIds)), bytesField(10, packed(memberTypes))));
    }

    static byte[] zlibBlob(String type, byte[] data) {
        Deflater deflater = new Deflater();
        deflater.setInput(data);
        deflater.finish();
        ByteArrayOutputStream zlib = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) zlib.write(buffer, 0, deflater.deflate(buffer));
        deflater.end();
        return blob(type, concat(varintField(2, data.length), bytesField(3, zlib.toByteArray())));
    }

    static byte[] rawBlob(String type, byte[] data) {
        return blob(type, bytesField(1, data));
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private static byte[] blob(String type, byte[] blob) {
        byte[] header = concat(bytesField(1, type.getBytes(StandardCharsets.UTF_8)), varintField(3, blob.length));
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(file)) {
            out.writeInt(header.length);
            out.write(header);
            out.write(blob);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return file.toByteArray();
    }

    private static byte[] packed(int[] values) {
        return concat(Arrays.stream(values).mapToObj(OsmPbfTestFiles::varint).toArray(byte[][]::new));
    }

    /** A packed list of signed, delta-coded values. */
    private static byte[] deltas(long[] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long previous = 0;
        for (long value : values) {
            long delta = value - previous;
            out.writeBytes(varint((delta << 1) ^ (delta >> 63)));
            previous = value;
        }
        return out.toByteArray();
    }

    private static byte[] bytesField(int field, byte[] content) {
        return concat(varint((long) field << 3 | 2), varint(content.length), content);
    }

    private static byte[] varintField(int field, long value) {
        return concat(varint((long) field << 3), varint(value));
    }

    private static byte[] varint(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while ((value & ~0x7fL) != 0) {
            out.write((int) (value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
        return out.toByteArray();
    }
}
