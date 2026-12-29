package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads one CSV file of a GTFS zip row by row. A missing file reads as empty. It works on the bytes of the file and
 * looks at a row only as far as it is asked for fields, as most rows of a feed belong to buses.
 *
 * <p>A row ends at every line end, also inside quotes. A quote anywhere opens or closes a quoted part, in which commas
 * don't separate, and is left out of the field. Every field is trimmed, a blank one reads as missing, and so does one
 * the row is too short for.
 */
final class GtfsCsvReader implements AutoCloseable {

    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final char BYTE_ORDER_MARK = '\uFEFF';
    // For looking at 8 bytes at a time: the same byte 8 times, and the highest bit of each byte
    private static final long EACH_BYTE = 0x0101010101010101L;
    private static final long HIGH_BITS = 0x8080808080808080L;
    private static final long QUOTES = EACH_BYTE * '"';
    // Where a search stops: at the bytes up to these
    private static final int LAST_LINE_END = '\r';
    private static final int LAST_FIELD_END = ',';
    static final int NO_DAY = Integer.MIN_VALUE;
    private static final int MAX_FAST_DIGITS = 9;

    private final InflatedBlocks blocks;
    private String[] headers = {};
    // The data, in the block's array or, where a cut-off row is longer than its headroom, in an own one
    private byte[] bytes;
    private byte[] block;
    // Where the data in bytes ends, and the end of its whole rows: a line end before it, or the start of the data
    private int dataEnd;
    private int rowsEnd;
    // The row: its start, and how far it was read; once lineEnded, that is its line end
    private int rowStart;
    private int cursor;
    private boolean lineEnded;
    private int fieldCount;
    private int[] fieldStarts;
    private int[] fieldEnds;

    private GtfsCsvReader(InflatedBlocks blocks) {
        this.blocks = blocks;
    }

    static GtfsCsvReader open(ZipFile zipFile, String fileName) throws IOException {
        Optional<ZipEntry> entry = findEntry(zipFile, fileName);
        if (entry.isEmpty()) return new GtfsCsvReader(null);
        InputStream in = zipFile.getInputStream(entry.get());
        InflatedBlocks blocks;
        try {
            blocks = new InflatedBlocks(in);
        } catch (Throwable e) {
            in.close();
            throw e;
        }
        return open(blocks);
    }

    /** Closes the blocks if this fails, also with an Error. */
    static GtfsCsvReader open(InflatedBlocks blocks) throws IOException {
        try {
            GtfsCsvReader reader = new GtfsCsvReader(blocks);
            if (reader.readBlock()) reader.readHeader();
            return reader;
        } catch (Throwable e) {
            blocks.close();
            throw e;
        }
    }

    /** The first value of the column that is not blank; empty also if the file or the column is missing. */
    static Optional<String> firstValue(ZipFile zipFile, String fileName, String column) throws IOException {
        try (GtfsCsvReader csv = open(zipFile, fileName)) {
            int index = csv.column(column);
            while (csv.next()) {
                String value = csv.text(index);
                if (value != null) return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    /** The feed file, at the top level of the zip or inside one top-level folder (the ÖBB zip has one, B35). */
    static Optional<ZipEntry> findEntry(ZipFile zipFile, String fileName) {
        ZipEntry topLevel = zipFile.getEntry(fileName);
        if (topLevel != null) return Optional.of(topLevel);
        return zipFile.stream()
                .filter(entry -> isInTopLevelFolder(entry.getName(), fileName))
                .map(ZipEntry.class::cast)
                .findFirst();
    }

    private static boolean isInTopLevelFolder(String entryName, String fileName) {
        int slash = entryName.indexOf('/');
        return slash > 0 && slash == entryName.lastIndexOf('/') && entryName.substring(slash + 1).equals(fileName);
    }

    private void readHeader() {
        cursor = rowStart;
        skipToLineEnd();
        String line = new String(bytes, rowStart, cursor - rowStart, StandardCharsets.UTF_8);
        // Java's UTF-8 decoder keeps a leading BOM, which would make the first column name unmatchable
        if (!line.isEmpty() && line.charAt(0) == BYTE_ORDER_MARK) line = line.substring(1);
        headers = split(line);
        fieldStarts = new int[headers.length];
        fieldEnds = new int[headers.length];
    }

    private static String[] split(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ',' && !inQuotes) {
                fields.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        fields.add(current.toString().trim());
        return fields.toArray(new String[0]);
    }

    /** Index of the named column, or -1 if the file has no such column. */
    int column(String name) {
        for (int i = 0; i < headers.length; i++) {
            if (headers[i].equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    /** Goes to the next row; false at the end of the file. */
    boolean next() throws IOException {
        if (bytes == null) return false;
        if (!lineEnded) skipToLineEnd();
        rowStart = bytes[cursor] == '\r' && cursor + 1 < rowsEnd && bytes[cursor + 1] == '\n' ? cursor + 2 : cursor + 1;
        if (rowStart >= rowsEnd && !readBlock()) return false;
        cursor = rowStart;
        lineEnded = false;
        fieldCount = 0;
        return true;
    }

    /** The field as text, or null if it is missing or blank. */
    String text(int column) {
        if (!find(column)) return null;
        int from = fieldStarts[column];
        int to = fieldEnds[column];
        boolean quoted = to - from >= 2 && bytes[from] == '"' && bytes[to - 1] == '"';
        String text = quoted ? decode(from + 1, to - 1) : decode(from, to);
        if (text.indexOf('"') >= 0) text = decode(from, to).replace("\"", "");
        text = text.trim();
        return text.isEmpty() ? null : text;
    }

    private String decode(int from, int to) {
        return new String(bytes, from, to - from, StandardCharsets.UTF_8);
    }

    /** Like {@link #text}, for a field that many rows share: rows with the same field get the same String. */
    String sharedText(int column, SharedTexts texts) {
        int number = numberIn(column, texts);
        return number < 0 ? null : texts.get(number);
    }

    /** The number of the field's text, a new one if it has none yet; -1 if the field is missing or blank. */
    int numberIn(int column, SharedTexts texts) {
        if (!find(column)) return -1;
        int number = texts.fields.findOrAdd(bytes, fieldStarts[column], fieldEnds[column]);
        if (number == texts.texts.size()) texts.texts.add(text(column));
        return texts.texts.get(number) == null ? -1 : number;
    }

    /** The different texts of a field, numbered by its bytes: a text the file writes in two ways has two numbers. */
    static final class SharedTexts {

        private final ByteTable fields = new ByteTable(0);
        private final List<String> texts = new ArrayList<>();

        String get(int number) {
            return texts.get(number);
        }

        int count() {
            return texts.size();
        }
    }

    boolean isText(int column, String value) {
        if (!find(column)) return false;
        int from = fieldStarts[column];
        if (value.length() == 1 && fieldEnds[column] == from + 1) return bytes[from] == value.charAt(0);
        return value.equals(text(column));
    }

    /** The whole number in the field, 0 if it is none. */
    int number(int column) {
        if (!find(column)) return 0;
        int quote = quoteLength(column);
        int from = fieldStarts[column] + quote;
        int to = fieldEnds[column] - quote;
        if (to == from) return 0;
        if (to - from > MAX_FAST_DIGITS) return parseInt(text(column));
        int number = 0;
        for (int i = from; i < to; i++) {
            int digit = bytes[i] - '0';
            if (digit < 0 || digit > 9) return parseInt(text(column));
            number = number * 10 + digit;
        }
        return number;
    }

    static int parseInt(String value) {
        if (value == null) return 0;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    double decimal(int column) {
        String value = text(column);
        if (value == null) return 0.0;
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    /** Whether the field is missing or blank. */
    boolean isBlank(int column) {
        if (!find(column) || fieldStarts[column] == fieldEnds[column]) return true;
        byte first = bytes[fieldStarts[column]];
        return (first <= ' ' || first == '"') && text(column) == null;
    }

    /** The time in the field as {@link GtfsTime#parseSeconds} reads it, 0 for a blank one. */
    int seconds(int column) {
        if (!find(column)) return 0;
        int quote = quoteLength(column);
        int from = fieldStarts[column] + quote;
        int to = fieldEnds[column] - quote;
        int length = to - from;
        // H:MM:SS or HH:MM:SS
        if (length == 7 || length == 8) {
            int colon = to - 6;
            int hours = length == 7 ? digit(from) : twoDigits(from);
            int minutes = twoDigits(colon + 1);
            int seconds = twoDigits(colon + 4);
            if ((hours | minutes | seconds) >= 0 && bytes[colon] == ':' && bytes[colon + 3] == ':') {
                return (hours * GtfsTime.MINUTES_PER_HOUR + minutes) * GtfsTime.SECONDS_PER_MINUTE + seconds;
            }
        }
        return GtfsTime.parseSeconds(text(column));
    }

    /** The day in the field, written YYYYMMDD, as its epoch day; {@link #NO_DAY} if it is none. */
    int epochDay(int column) {
        if (!find(column)) return NO_DAY;
        int quote = quoteLength(column);
        int from = fieldStarts[column] + quote;
        try {
            if (fieldEnds[column] - quote - from == 8) {
                int century = twoDigits(from);
                int year = twoDigits(from + 2);
                int month = twoDigits(from + 4);
                int day = twoDigits(from + 6);
                if ((century | year | month | day) >= 0) {
                    return (int) LocalDate.of(century * 100 + year, month, day).toEpochDay();
                }
            }
            String text = text(column);
            return text == null ? NO_DAY : (int) LocalDate.parse(text, DateTimeFormatter.BASIC_ISO_DATE).toEpochDay();
        } catch (DateTimeException e) {
            return NO_DAY;
        }
    }

    /** 1 for a field in quotes. What is not a digit between them, such as another quote, is found by its reader. */
    private int quoteLength(int column) {
        int from = fieldStarts[column];
        int to = fieldEnds[column];
        return to - from >= 2 && bytes[from] == '"' && bytes[to - 1] == '"' ? 1 : 0;
    }

    /** Negative if the bytes are not digits. */
    private int twoDigits(int at) {
        int tens = digit(at);
        int ones = digit(at + 1);
        return (tens | ones) < 0 ? -1 : tens * 10 + ones;
    }

    private int digit(int at) {
        int digit = bytes[at] - '0';
        return digit > 9 ? -1 : digit;
    }

    /** The index of the ID in the field, or {@link KnownIds#UNKNOWN}, also for a missing field. */
    int indexIn(int column, KnownIds ids) {
        // The rows of a trip follow each other, so most are done here, before the row is looked at
        if (column == 0 && fieldCount == 0 && ids.isLastBeforeComma(bytes, rowStart, rowsEnd)) return ids.lastIndex();
        if (!find(column)) return KnownIds.UNKNOWN;
        int from = fieldStarts[column];
        int to = fieldEnds[column];
        if (!ids.isLast(bytes, from, to)) ids.remember(bytes, from, to, indexOf(from, to, column, ids));
        return ids.lastIndex();
    }

    private int indexOf(int from, int to, int column, KnownIds ids) {
        if (to - from >= 2 && bytes[from] == '"' && bytes[to - 1] == '"') {
            from++;
            to--;
        }
        if (to > from && bytes[from] > ' ' && bytes[to - 1] > ' ' && isAsciiWithoutQuotes(from, to)) {
            return ids.indexOf(bytes, from, to);
        }
        String id = text(column);
        return id == null ? KnownIds.UNKNOWN : ids.indexOf(id);
    }

    /** Reads the row up to the column; false if the row or the file lacks it. */
    private boolean find(int column) {
        if (column < 0) return false;
        while (fieldCount <= column) {
            if (lineEnded) return false;
            fieldStarts[fieldCount] = cursor;
            boolean inQuotes = false;
            int at = nextUpTo(LAST_FIELD_END, cursor);
            for (byte b = bytes[at]; !(b == ',' && !inQuotes) && b != '\n' && b != '\r'; b = bytes[at]) {
                if (b == '"') inQuotes = !inQuotes;
                at = nextUpTo(LAST_FIELD_END, at + 1);
            }
            fieldEnds[fieldCount++] = at;
            lineEnded = bytes[at] != ',';
            cursor = lineEnded ? at : at + 1;
        }
        return true;
    }

    private void skipToLineEnd() {
        int at = nextUpTo(LAST_LINE_END, cursor);
        // Tabs and the like are no line ends
        while (bytes[at] != '\n' && bytes[at] != '\r') at = nextUpTo(LAST_LINE_END, at + 1);
        cursor = at;
        lineEnded = true;
    }

    /**
     * Where the next ASCII byte is that is not above {@code last}, from {@code at} on. Every row has a line end before
     * rowsEnd, so a search in a row needs no other end.
     */
    private int nextUpTo(int last, int at) {
        for (; at + Long.BYTES <= rowsEnd; at += Long.BYTES) {
            long eight = (long) LONGS.get(bytes, at);
            long found = (eight - EACH_BYTE * (last + 1)) & ~eight & HIGH_BITS;
            // Of the bits set, the lowest is always a right one
            if (found != 0) return at + Long.numberOfTrailingZeros(found) / Byte.SIZE;
        }
        while (bytes[at] > last || bytes[at] < 0) at++;
        return at;
    }

    private boolean isAsciiWithoutQuotes(int from, int to) {
        int at = from;
        for (; at + Long.BYTES <= to; at += Long.BYTES) {
            long eight = (long) LONGS.get(bytes, at);
            long unlikeQuotes = eight ^ QUOTES;
            if ((eight & HIGH_BITS | (unlikeQuotes - EACH_BYTE) & ~unlikeQuotes & HIGH_BITS) != 0) return false;
        }
        for (; at < to; at++) {
            if (bytes[at] < 0 || bytes[at] == '"') return false;
        }
        return true;
    }

    /** Reads on until there is a whole row, which starts at rowStart; false if there is none left. */
    private boolean readBlock() throws IOException {
        do {
            byte[] rest = bytes == null ? new byte[0] : Arrays.copyOfRange(bytes, rowsEnd, dataEnd);
            if (block != null) blocks.recycle(block);
            InflatedBlocks.Block next = blocks.next();
            if (next == null) return readLastRow(rest);
            block = next.bytes();
            bytes = block;
            dataEnd = next.end();
            rowStart = blocks.headroom() - rest.length;
            if (rowStart < 0) {
                int blockBytes = dataEnd - blocks.headroom();
                bytes = Arrays.copyOf(rest, rest.length + blockBytes);
                System.arraycopy(block, blocks.headroom(), bytes, rest.length, blockBytes);
                dataEnd = bytes.length;
                rowStart = 0;
            } else {
                System.arraycopy(rest, 0, bytes, rowStart, rest.length);
            }
            rowsEnd = endOfWholeRows();
        } while (rowsEnd == rowStart);
        return true;
    }

    /** Where the last row in bytes ends; a \r at the end of the data may be half of a \r\n, so it doesn't count. */
    private int endOfWholeRows() {
        int at = bytes[dataEnd - 1] == '\r' ? dataEnd - 2 : dataEnd - 1;
        while (at >= rowStart && bytes[at] != '\n' && bytes[at] != '\r') at--;
        return at + 1;
    }

    private boolean readLastRow(byte[] rest) {
        block = null;
        if (rest.length == 0) {
            bytes = null;
            return false;
        }
        boolean endsWithLineEnd = rest[rest.length - 1] == '\r';
        bytes = endsWithLineEnd ? rest : Arrays.copyOf(rest, rest.length + 1);
        if (!endsWithLineEnd) bytes[rest.length] = '\n';
        rowStart = 0;
        rowsEnd = bytes.length;
        dataEnd = rowsEnd;
        return true;
    }

    @Override
    public void close() throws IOException {
        if (blocks != null) blocks.close();
    }
}
