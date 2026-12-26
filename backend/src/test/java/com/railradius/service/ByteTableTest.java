package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class ByteTableTest {

    private static final int LOOKUPS = 50_000;
    private static final int KEYS = 9_000;
    private static final int MAX_LENGTH = 40;

    /** Keys of every length, some a prefix of others or all zeros, cut out of a larger array. */
    @Test
    void everyKeyKeepsItsNumberWhileTheTableGrows() {
        Random random = new Random(1);
        ByteTable table = new ByteTable(0);
        Map<String, Integer> numbers = new HashMap<>();
        for (int i = 0; i < LOOKUPS; i++) {
            int key = random.nextInt(KEYS);
            byte[] bytes = (key % 7 == 0 ? "\0".repeat(key % MAX_LENGTH)
                    : ("x" + key).repeat(MAX_LENGTH).substring(0, key % MAX_LENGTH)).getBytes(StandardCharsets.UTF_8);
            byte[] file = new byte[bytes.length + 5];
            random.nextBytes(file);
            System.arraycopy(bytes, 0, file, 2, bytes.length);
            Integer known = numbers.get(new String(bytes, StandardCharsets.UTF_8));

            assertThat(table.find(file, 2, 2 + bytes.length)).isEqualTo(known == null ? -1 : known);
            int number = table.findOrAdd(file, 2, 2 + bytes.length);
            assertThat(number).isEqualTo(known == null ? numbers.size() : known);
            numbers.put(new String(bytes, StandardCharsets.UTF_8), number);
        }
    }
}
