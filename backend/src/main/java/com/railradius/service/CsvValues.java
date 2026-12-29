package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.util.ArrayList;
import java.util.List;

/** What the header line of a CSV file, or the bytes of one of its fields, say; {@link GtfsCsvReader} finds them. */
final class CsvValues {

    private CsvValues() {
    }

    /** The trimmed fields of a line; a quote opens or closes a part in which commas don't separate, and is left out. */
    static String[] split(String line) {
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

    /** The number that the digits from {@code from} to {@code to}, at most 9, make; -1 if one is no digit. */
    static int wholeNumber(byte[] bytes, int from, int to) {
        int number = 0;
        for (int i = from; i < to; i++) {
            int digit = bytes[i] - '0';
            if (digit < 0 || digit > 9) return -1;
            number = number * 10 + digit;
        }
        return number;
    }

    /** The seconds of a time written H:MM:SS or HH:MM:SS; -1 for anything else. */
    static int clockSeconds(byte[] bytes, int from, int to) {
        int length = to - from;
        if (length != 7 && length != 8) return -1;
        int colon = to - 6;
        int hours = length == 7 ? digit(bytes, from) : twoDigits(bytes, from);
        int minutes = twoDigits(bytes, colon + 1);
        int seconds = twoDigits(bytes, colon + 4);
        if ((hours | minutes | seconds) < 0 || bytes[colon] != ':' || bytes[colon + 3] != ':') return -1;
        return (hours * GtfsTime.MINUTES_PER_HOUR + minutes) * GtfsTime.SECONDS_PER_MINUTE + seconds;
    }

    /** Negative if the bytes are not digits. */
    static int twoDigits(byte[] bytes, int at) {
        int tens = digit(bytes, at);
        int ones = digit(bytes, at + 1);
        return (tens | ones) < 0 ? -1 : tens * 10 + ones;
    }

    private static int digit(byte[] bytes, int at) {
        int digit = bytes[at] - '0';
        return digit > 9 ? -1 : digit;
    }
}
