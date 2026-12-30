package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/** Reads the days each service of one feed runs from calendar.txt and calendar_dates.txt. */
@Slf4j
final class ServiceCalendarReader {

    private static final List<String> WEEKDAY_COLUMNS =
            List.of("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday");
    private static final String RUNS_ON_WEEKDAY = "1";
    private static final String SERVICE_ADDED = "1";
    private static final String SERVICE_REMOVED = "2";
    // 5 January 1970, as an epoch day
    private static final int FIRST_MONDAY = 4;

    private ServiceCalendarReader() {}

    /** One service's days while the files are read; bit i is epoch day baseDay + i. */
    private static final class DayBits {
        private int baseDay;
        private BitSet bits = new BitSet();

        void set(int epochDay, boolean runs) {
            if (!runs) {
                if (epochDay >= baseDay) bits.clear(epochDay - baseDay);
                return;
            }
            if (bits.isEmpty()) {
                baseDay = epochDay;
            } else if (epochDay < baseDay) {
                rebase(epochDay);
            }
            bits.set(epochDay - baseDay);
        }

        // Rare: calendar_dates.txt adds a day before every day seen so far
        private void rebase(int newBaseDay) {
            BitSet moved = new BitSet();
            int shift = baseDay - newBaseDay;
            bits.stream().forEach(i -> moved.set(i + shift));
            bits = moved;
            baseDay = newBaseDay;
        }
    }

    /** The services of both files by raw ID, and by the bytes of the ID, as most rows repeat one. */
    private static final class Services {
        private final Map<String, DayBits> byId = new HashMap<>();
        private final GtfsCsvReader.SharedTexts ids = new GtfsCsvReader.SharedTexts();
        private final List<DayBits> byNumber = new ArrayList<>();

        /** {@code number} is one of {@link #ids}. */
        DayBits of(int number) {
            while (byNumber.size() <= number) byNumber.add(null);
            DayBits days = byNumber.get(number);
            if (days == null) {
                days = byId.computeIfAbsent(ids.get(number), k -> new DayBits());
                byNumber.set(number, days);
            }
            return days;
        }
    }

    /** raw service ID -> its days. Empty if the feed has neither file. */
    static Map<String, ServiceDays> load(ZipFile zipFile) throws IOException {
        Services services = new Services();
        int malformedRows = readWeeklyPatterns(zipFile, services) + readExceptions(zipFile, services);
        if (malformedRows > 0) {
            FeedWarnings.warn(log, "  Calendar: {} rows with a malformed date skipped", malformedRows);
        }
        Map<String, ServiceDays> result = new HashMap<>(services.byId.size() * 2);
        services.byId.forEach((id, days) -> result.put(id, ServiceDays.of(days.bits, days.baseDay)));
        log.info("  Calendar: {} services", result.size());
        return result;
    }

    /** Returns the number of malformed rows. */
    private static int readWeeklyPatterns(ZipFile zipFile, Services services) throws IOException {
        int malformedRows = 0;
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "calendar.txt")) {
            int idCol = csv.column("service_id");
            int startCol = csv.column("start_date");
            int endCol = csv.column("end_date");
            int[] weekdayCols = WEEKDAY_COLUMNS.stream().mapToInt(csv::column).toArray();
            boolean[] runs = new boolean[weekdayCols.length];
            while (csv.next()) {
                int id = csv.numberIn(idCol, services.ids);
                int start = csv.epochDay(startCol);
                int end = csv.epochDay(endCol);
                if (id < 0 || start == GtfsCsvReader.NO_DAY || end == GtfsCsvReader.NO_DAY) {
                    malformedRows++;
                    continue;
                }
                DayBits days = services.of(id);
                for (int i = 0; i < runs.length; i++) runs[i] = csv.isText(weekdayCols[i], RUNS_ON_WEEKDAY);
                for (int day = start; day <= end; day++) {
                    if (runs[Math.floorMod(day - FIRST_MONDAY, runs.length)]) days.set(day, true);
                }
            }
        }
        return malformedRows;
    }

    /** Returns the number of malformed rows. */
    private static int readExceptions(ZipFile zipFile, Services services) throws IOException {
        int malformedRows = 0;
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "calendar_dates.txt")) {
            int idCol = csv.column("service_id");
            int dateCol = csv.column("date");
            int typeCol = csv.column("exception_type");
            while (csv.next()) {
                int id = csv.numberIn(idCol, services.ids);
                int day = csv.epochDay(dateCol);
                boolean added = csv.isText(typeCol, SERVICE_ADDED);
                if (id < 0 || day == GtfsCsvReader.NO_DAY || !added && !csv.isText(typeCol, SERVICE_REMOVED)) {
                    malformedRows++;
                    continue;
                }
                services.of(id).set(day, added);
            }
        }
        return malformedRows;
    }
}
