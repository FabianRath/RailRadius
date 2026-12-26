package com.railradius.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The IDs a file's rows are looked up for, such as the rail trips in stop_times.txt, where most rows belong to other
 * trips: {@link GtfsCsvReader#indexIn} finds them by the bytes of the file. For one reader at a time.
 */
final class KnownIds {

    static final int UNKNOWN = -1;

    private final List<String> ids;
    // Only the IDs of ASCII characters, whose bytes are the same in every file; byText has all
    private final ByteTable ascii;
    private final int[] indexByAscii;
    private Map<String, Integer> byText;
    // The field looked up last, with a comma behind it
    private byte[] last = {};
    private int lastLength = UNKNOWN;
    private boolean lastEndedAtComma;
    private int lastIndex;

    KnownIds(Collection<String> ids) {
        this.ids = new ArrayList<>(ids);
        ascii = new ByteTable(ids.size());
        indexByAscii = new int[ids.size()];
        for (int i = 0; i < this.ids.size(); i++) {
            byte[] bytes = this.ids.get(i).getBytes(StandardCharsets.UTF_8);
            if (bytes.length == this.ids.get(i).length()) indexByAscii[ascii.findOrAdd(bytes, 0, bytes.length)] = i;
        }
    }

    int size() {
        return ids.size();
    }

    String id(int index) {
        return ids.get(index);
    }

    /** The index of an ID given as its ASCII bytes. */
    int indexOf(byte[] bytes, int from, int to) {
        int key = ascii.find(bytes, from, to);
        return key < 0 ? UNKNOWN : indexByAscii[key];
    }

    /** Whether the bytes are those of the field looked up last. */
    boolean isLast(byte[] bytes, int from, int to) {
        return to - from == lastLength && Arrays.equals(last, 0, lastLength, bytes, from, to);
    }

    /**
     * Whether the bytes up to {@code limit} start with the field looked up last and a comma that ends it. A field that
     * ended with its row may have an open quote, in which a comma ends nothing.
     */
    boolean isLastBeforeComma(byte[] bytes, int from, int limit) {
        int length = lastLength + 1;
        return lastEndedAtComma && from + length <= limit && Arrays.equals(last, 0, length, bytes, from, from + length);
    }

    void remember(byte[] bytes, int from, int to, int index) {
        lastEndedAtComma = bytes[to] == ',';
        lastLength = to - from;
        lastIndex = index;
        if (last.length <= lastLength) last = new byte[lastLength * 2 + 1];
        System.arraycopy(bytes, from, last, 0, lastLength);
        last[lastLength] = ',';
    }

    int lastIndex() {
        return lastIndex;
    }

    int indexOf(String id) {
        if (byText == null) {
            byText = HashMap.newHashMap(ids.size());
            for (int i = 0; i < ids.size(); i++) byText.put(ids.get(i), i);
        }
        return byText.getOrDefault(id, UNKNOWN);
    }
}
