package com.railradius.service;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** How {@link GtfsCsvReader} reads a file, written down simply: decode it, cut it into lines, look at each letter. */
final class PlainCsvReader {

    private PlainCsvReader() {}

    /** The rows of the file, the header first; a missing or blank field is null. */
    static List<List<String>> rows(byte[] file) throws IOException {
        List<List<String>> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(file), StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                boolean byteOrderMark = rows.isEmpty() && line.startsWith("\uFEFF");
                rows.add(fields(byteOrderMark ? line.substring(1) : line));
            }
        }
        return rows;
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
