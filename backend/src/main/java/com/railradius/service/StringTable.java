package com.railradius.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Strings by index, each stored once, for a {@link BinaryBlocks} file; no string is {@link #NONE}. */
final class StringTable {

    static final int NONE = -1;

    private final Map<String, Integer> indexes = new HashMap<>();
    private final List<String> strings = new ArrayList<>();

    int index(String value) {
        if (value == null) return NONE;
        return indexes.computeIfAbsent(value, k -> {
            strings.add(k);
            return strings.size() - 1;
        });
    }

    /** The strings by index. */
    PackedStrings packed() {
        return PackedStrings.of(strings);
    }

    void writeTo(BinaryBlocks.Writer out) throws IOException {
        packed().writeTo(out);
    }

    /** The strings by index, decoded once, so equal strings share one instance (S16). */
    static String[] readFrom(BinaryBlocks.Reader in) throws IOException {
        PackedStrings packed = PackedStrings.readFrom(in);
        String[] strings = new String[packed.size()];
        for (int i = 0; i < strings.length; i++) strings[i] = packed.get(i);
        return strings;
    }

    static String at(String[] strings, int index) {
        return index == NONE ? null : strings[index];
    }
}
