package com.railradius.service;

import com.railradius.util.GtfsTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GtfsCsvReaderTest {

    private static final int FILES = 4_000;
    private static final int COLUMNS = 4;
    private static final List<String> NAMES = List.of("trip_id", "stop_id", "departure_time", "stop_sequence");
    private static final int[] BLOCK_BYTES = {1, 2, 3, 7, 16, 61, 1000};
    private static final int[] HEADROOMS = {0, 1, 8, 64};
    private static final Pattern EIGHT_DIGITS = Pattern.compile("[0-9]{8}");
    // Pieces that make up fields: plain ones, and every trap known (quotes, blanks, control characters, broken UTF-8)
    private static final byte[][] PLAIN = bytes("T1", "T2", "T10", "trip-with-a-long-id-1", "trip-with-a-long-id-2",
            "a", "8:05:00", "08:05:00", "25:61:07", "12", "007", "3", "20260131", "20260230", "20261301");
    private static final byte[][] NASTY = {{'"'}, {'"'}, {'"', '"'}, {' '}, {'\t'}, {0}, {','}, {'\r'}, {0x0B}, {0x1F},
            {'-', '1'}, {'+', '2'}, {'8', ':', '5'}, {':'}, {'1', '.', '0'}, utf8("9999999999"),
            utf8("ü"), utf8("日本"), utf8("𝟗"), utf8("٣"), utf8("\u00A0"), utf8("\uFEFF"), utf8("\u0085"),
            utf8("\u2028"), {(byte) 0xE2, (byte) 0x82}, {(byte) 0xC3}, {(byte) 0xF0, (byte) 0x90}, {(byte) 0xFF},
            {(byte) 0x80}, {(byte) 0xED, (byte) 0xA0, (byte) 0x80}, {(byte) 0xC0, (byte) 0xAF},
            {(byte) 0xF0, (byte) 0x90, (byte) 0x80}};

    /** Random files, read field by field like the plain reader reads them, however the blocks cut the rows. */
    @ParameterizedTest
    @ValueSource(ints = {0, 5, 40})
    void everyFieldReadsAsAPlainReaderReadsIt(int nastyPercent) throws IOException {
        Random random = new Random(nastyPercent);
        for (int i = 0; i < FILES; i++) {
            byte[] file = file(random, nastyPercent);
            int headroom = HEADROOMS[random.nextInt(HEADROOMS.length)];
            int blockBytes = BLOCK_BYTES[random.nextInt(BLOCK_BYTES.length)];
            assertSameRows(file, headroom, blockBytes, random);
        }
    }

    @Test
    void aFailureOfTheZipReachesTheReader() throws IOException {
        InputStream cutOff = new InputStream() {
            private int count;

            @Override
            public int read() throws IOException {
                if (count++ > 5000) throw new IOException("cut off");
                return count % 10 == 0 ? '\n' : 'a';
            }
        };
        try (GtfsCsvReader csv = GtfsCsvReader.open(new InflatedBlocks(cutOff, 64, 1000))) {
            assertThatThrownBy(() -> {
                while (csv.next()) csv.text(0);
            }).isInstanceOf(IOException.class).hasMessage("cut off");
        }
    }

    private static void assertSameRows(byte[] file, int headroom, int blockBytes, Random random) throws IOException {
        List<List<String>> rows = PlainCsvReader.rows(file);
        Supplier<String> description =
                () -> "headroom %d, blocks of %d, file %s".formatted(headroom, blockBytes, readable(file));
        Set<String> ids = new LinkedHashSet<>();
        for (List<String> row : rows) {
            for (String field : row) if (field != null && random.nextInt(3) == 0) ids.add(field);
        }
        KnownIds knownIds = new KnownIds(ids);
        List<String> idList = List.copyOf(ids);
        GtfsCsvReader.SharedTexts shared = new GtfsCsvReader.SharedTexts();
        int idColumn = random.nextInt(2);
        InflatedBlocks blocks = new InflatedBlocks(new ByteArrayInputStream(file), headroom, blockBytes);
        try (GtfsCsvReader csv = GtfsCsvReader.open(blocks)) {
            int columns = rows.isEmpty() ? 0 : rows.getFirst().size();
            for (int i = 0; i < columns; i++) {
                String name = rows.getFirst().get(i);
                if (name == null) continue;
                int first = rows.getFirst().stream().map(n -> n != null && n.equalsIgnoreCase(name)).toList()
                        .indexOf(true);
                assertThat(csv.column(name)).as(description).isEqualTo(first);
            }
            for (int r = 1; r < rows.size(); r++) {
                assertThat(csv.next()).as(description).isTrue();
                if (random.nextInt(4) != 0) {
                    String id = idColumn < columns ? value(rows.get(r), idColumn) : null;
                    int expected = id == null ? KnownIds.UNKNOWN : idList.indexOf(id);
                    assertThat(csv.indexIn(idColumn < columns ? idColumn : -1, knownIds)).as(description)
                            .isEqualTo(expected);
                }
                for (int asked = random.nextInt(4); asked > 0 && columns > 0; asked--) {
                    int column = random.nextInt(columns);
                    String value = value(rows.get(r), column);
                    assertThat(csv.text(column)).as(description).isEqualTo(value);
                    assertThat(csv.sharedText(column, shared)).as(description).isEqualTo(value);
                    assertThat(csv.isBlank(column)).as(description).isEqualTo(value == null);
                    assertThat(csv.isText(column, "3")).as(description).isEqualTo("3".equals(value));
                    assertThat(csv.number(column)).as(description).isEqualTo(GtfsCsvReader.parseInt(value));
                    assertThat(csv.seconds(column)).as(description).isEqualTo(GtfsTime.parseSeconds(value));
                    assertThat(csv.epochDay(column)).as(description).isEqualTo(epochDay(value));
                }
                assertThat(csv.text(-1)).isNull();
            }
            assertThat(csv.next()).as(description).isFalse();
            assertThat(csv.next()).as(description).isFalse();
        }
    }

    private static int epochDay(String value) {
        // Almost no field is a date, and a failed parse costs an exception
        if (value == null || !EIGHT_DIGITS.matcher(value).matches()) return GtfsCsvReader.NO_DAY;
        try {
            return (int) LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE).toEpochDay();
        } catch (DateTimeParseException _) {
            return GtfsCsvReader.NO_DAY;
        }
    }

    private static String value(List<String> row, int column) {
        return column < row.size() ? row.get(column) : null;
    }

    private static byte[] file(Random random, int nastyPercent) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        if (random.nextInt(4) == 0) file.writeBytes(utf8("\uFEFF"));
        if (random.nextInt(20) != 0) file.writeBytes(utf8(String.join(",", NAMES)));
        String lineEnd = List.of("\n", "\r\n", "\r").get(random.nextInt(3));
        List<byte[]> firstFields = new ArrayList<>();
        for (int row = random.nextInt(12); row > 0; row--) {
            file.writeBytes(utf8(random.nextInt(100) < nastyPercent ? "\r" : lineEnd));
            int fields = random.nextInt(10) == 0 ? random.nextInt(COLUMNS + 3) : COLUMNS;
            for (int i = 0; i < fields; i++) {
                if (i > 0) file.write(',');
                byte[] field = field(random, nastyPercent);
                // Rows of one trip follow each other
                if (i == 0 && !firstFields.isEmpty() && random.nextInt(3) > 0) field = firstFields.getLast();
                if (i == 0) firstFields.add(field);
                file.writeBytes(field);
            }
        }
        if (random.nextBoolean()) file.writeBytes(utf8(lineEnd));
        return file.toByteArray();
    }

    private static byte[] field(Random random, int nastyPercent) {
        ByteArrayOutputStream field = new ByteArrayOutputStream();
        boolean quoted = random.nextInt(4) == 0;
        if (quoted) field.write('"');
        do {
            byte[][] pieces = random.nextInt(100) < nastyPercent ? NASTY : PLAIN;
            if (random.nextInt(8) > 0) field.writeBytes(pieces[random.nextInt(pieces.length)]);
        } while (random.nextInt(100) < nastyPercent);
        if (quoted) field.write('"');
        return field.toByteArray();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[][] bytes(String... texts) {
        return List.of(texts).stream().map(GtfsCsvReaderTest::utf8).toArray(byte[][]::new);
    }

    private static String readable(byte[] file) {
        StringBuilder text = new StringBuilder();
        for (byte b : file) text.append(b >= ' ' && b != '\\' ? String.valueOf((char) b) : "\\x%02X".formatted(b));
        return text.toString();
    }
}
