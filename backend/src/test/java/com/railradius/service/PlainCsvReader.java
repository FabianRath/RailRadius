package com.railradius.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** How {@link GtfsCsvReader} reads a file, written down simply: decode it, cut it into lines, look at each letter. */
final class PlainCsvReader {

    private PlainCsvReader() {}

    /** The rows of the file, the header first; a missing or blank field is null. */
    static List<List<String>> rows(byte[] file) {
        String text = new String(file, StandardCharsets.UTF_8);
        return (text.startsWith("\uFEFF") ? text.substring(1) : text).lines().map(PlainCsvReader::fields).toList();
    }

    private static List<String> fields(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (char c : line.toCharArray()) {
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ',' && !inQuotes) {
                fields.add(blankToNull(current));
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        fields.add(blankToNull(current));
        return fields;
    }

    private static String blankToNull(StringBuilder field) {
        String text = field.toString().trim();
        return text.isEmpty() ? null : text;
    }
}
