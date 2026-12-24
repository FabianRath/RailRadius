package com.railradius.service;

import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/**
 * Moves a feed's times from its own clock, its {@code agency_timezone}, onto the reference clock on which the times of
 * all feeds are compared (#242). The reference clock is {@link #REFERENCE_ZONE}: most feeds use it, so their times
 * stay as they are, and every zone of the EU rules changes to summer time at the same instant, so a European feed's
 * times move by the same amount on every day. A zone that changes on other days or never (Turkey, China) moves by
 * different amounts before and after a change of either clock, so its services are split by the amount.
 */
@Slf4j
final class FeedClock {

    static final ZoneId REFERENCE_ZONE = ZoneId.of("Europe/Berlin");

    /** The clock of a feed without a usable {@code agency_timezone}: its times are taken as reference times. */
    static final FeedClock REFERENCE = new FeedClock(REFERENCE_ZONE, 0);

    /** The days, on the reference clock, of a trip whose times move by {@code shiftSeconds}. */
    record Part(int shiftSeconds, ServiceDays days) {}

    private final ZoneId zone;
    // The day whose amount a trip without calendar days moves by
    private final int todayEpochDay;
    private final Map<Integer, Integer> shiftByDay = new HashMap<>();
    private final Map<Integer, Integer> noonToNoon = new HashMap<>();

    FeedClock(ZoneId zone, int todayEpochDay) {
        this.zone = zone;
        this.todayEpochDay = todayEpochDay;
    }

    /**
     * The clock of the feed's agency.txt: its first {@code agency_timezone}, as GTFS has all agencies of a feed share
     * one. {@link #REFERENCE} if it names none or no known zone.
     */
    static FeedClock read(ZipFile zipFile, int todayEpochDay) throws IOException {
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "agency.txt")) {
            int zoneCol = csv.column("agency_timezone");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String zoneId = field(row, zoneCol);
                if (zoneId == null) continue;
                Optional<ZoneId> zone = zoneOf(zoneId);
                if (zone.isEmpty()) break;
                log.info("  Time zone: {}", zone.get());
                return new FeedClock(zone.get(), todayEpochDay);
            }
        }
        log.warn("  No known agency_timezone: times are taken as {} times", REFERENCE_ZONE);
        return REFERENCE;
    }

    /** The zone of an IANA ID such as {@code Europe/London}; empty with a WARN for one Java doesn't know. */
    static Optional<ZoneId> zoneOf(String zoneId) {
        try {
            return Optional.of(ZoneId.of(zoneId));
        } catch (DateTimeException e) {
            log.warn("  Unknown time zone '{}'", zoneId);
            return Optional.empty();
        }
    }

    ZoneId zone() {
        return zone;
    }

    /**
     * Seconds to add to the feed's times on this service day to get reference times. GTFS counts a day's times from
     * noon minus 12 h, so the clocks are compared at noon.
     */
    int shiftSeconds(int epochDay) {
        if (zone.equals(REFERENCE_ZONE)) return 0;
        return shiftByDay.computeIfAbsent(epochDay, day -> {
            Instant noon = LocalDate.ofEpochDay(day).atTime(LocalTime.NOON).atZone(zone).toInstant();
            return REFERENCE_ZONE.getRules().getOffset(noon).getTotalSeconds()
                    - zone.getRules().getOffset(noon).getTotalSeconds();
        });
    }

    /**
     * The days of a trip that first leaves at {@code firstDepartureSeconds} on the reference clock, grouped by how far
     * its times move, by ascending amount: one part for a trip whose amount never changes. Where it would then leave
     * before midnight it runs a day earlier, so no time is negative, later in its times by the time from that day's
     * noon to the next: 24 h, but 23 or 25 where the reference clock changes in between. A service without days, or
     * {@link ServiceDays#EVERY_DAY}, moves by today's amount.
     */
    List<Part> parts(ServiceDays days, int firstDepartureSeconds) {
        if (days == ServiceDays.EVERY_DAY || days.isEmpty()) {
            int shift = shiftSeconds(todayEpochDay);
            return List.of(firstDepartureSeconds + shift >= 0 ? new Part(shift, days)
                    : new Part(shift + GtfsTime.SECONDS_PER_DAY, days.movedBack(1)));
        }
        int dayBeforeFirst = days.epochDays().findFirst().orElseThrow() - 1;
        Map<Integer, BitSet> daysByShift = new TreeMap<>();
        boolean dayEarlier = false;
        for (int day : days.epochDays().toArray()) {
            int shift = shiftSeconds(day);
            int referenceDay = day;
            if (firstDepartureSeconds + shift < 0) {
                shift += secondsFromNoonBefore(day);
                referenceDay--;
                dayEarlier = true;
            }
            daysByShift.computeIfAbsent(shift, k -> new BitSet()).set(referenceDay - dayBeforeFirst);
        }
        if (daysByShift.size() == 1 && !dayEarlier) {
            return List.of(new Part(daysByShift.keySet().iterator().next(), days));
        }
        return daysByShift.entrySet().stream()
                .map(entry -> new Part(entry.getKey(), ServiceDays.of(entry.getValue(), dayBeforeFirst)))
                .toList();
    }

    /** From the reference clock's noon of the day before to its noon of this day. */
    private int secondsFromNoonBefore(int epochDay) {
        return noonToNoon.computeIfAbsent(epochDay, day -> {
            LocalDate date = LocalDate.ofEpochDay(day);
            return (int) Duration.between(date.minusDays(1).atTime(LocalTime.NOON).atZone(REFERENCE_ZONE),
                    date.atTime(LocalTime.NOON).atZone(REFERENCE_ZONE)).toSeconds();
        });
    }
}
