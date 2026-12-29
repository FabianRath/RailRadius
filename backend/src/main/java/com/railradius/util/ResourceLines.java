package com.railradius.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads line files with {@code #} comments: the rule files on the classpath and lists on disk, such as the feed list.
 */
public final class ResourceLines {

    private static final String HEADING_PREFIX = "## ";
    // Some editors put one in front of a file
    private static final String BYTE_ORDER_MARK = "\uFEFF";

    /** A line with the heading above it; heading is null for a line above the first heading. */
    public record HeadedLine(String heading, String line) {}

    private ResourceLines() {}

    /** Like {@link #read(String)}, each line with the last {@code ## } heading above it. */
    public static List<HeadedLine> readUnderHeadings(String resource) {
        return underHeadings(readRaw(resource));
    }

    /** Like {@link #readUnderHeadings(String)}, for a file. */
    public static List<HeadedLine> readUnderHeadings(Path file) {
        return underHeadings(readRaw(file));
    }

    private static List<HeadedLine> underHeadings(List<String> rawLines) {
        List<HeadedLine> lines = new ArrayList<>();
        String heading = null;
        for (String line : rawLines) {
            if (line.startsWith(HEADING_PREFIX)) {
                heading = line.substring(HEADING_PREFIX.length()).strip();
            } else if (!isBlankOrComment(line)) {
                lines.add(new HeadedLine(heading, line));
            }
        }
        return lines;
    }

    /** The resource's lines without blank lines and # comments. */
    public static List<String> read(String resource) {
        return withoutComments(readRaw(resource));
    }

    /** Like {@link #read(String)}, for a file. */
    public static List<String> read(Path file) {
        return withoutComments(readRaw(file));
    }

    /** The {@code ;} separated fields of a rule line, stripped; empty ones at the end are left out. */
    public static List<String> fields(String line) {
        return Arrays.stream(line.split(";")).map(String::strip).toList();
    }

    /** The resource's lines, stripped. */
    private static List<String> readRaw(String resource) {
        try (InputStream in = ResourceLines.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Missing classpath resource " + resource);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Like {@link #readRaw(String)}, for a file. */
    private static List<String> readRaw(Path file) {
        try {
            return Files.readAllLines(file).stream().map(line -> line.replace(BYTE_ORDER_MARK, "").strip()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> withoutComments(List<String> rawLines) {
        return rawLines.stream().filter(line -> !isBlankOrComment(line)).toList();
    }

    private static boolean isBlankOrComment(String line) {
        return line.isEmpty() || line.startsWith("#");
    }
}
