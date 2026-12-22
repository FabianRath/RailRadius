package com.railradius.service;

import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.DateTimeException;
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

    /** The days of a service on which its times move by {@code shiftSeconds}. */
    record Part(int shiftSeconds, ServiceDays days) {}

    private final ZoneId zone;
    // The day whose amount a trip without calendar days moves by
    private final int todayEpochDay;
    private final Map<Integer, Integer> shiftByDay = new HashMap<>();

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
     * The service's days grouped by how far their times move, by ascending amount: one part for a service whose
     * amount never changes. A service without days, or {@link ServiceDays#EVERY_DAY}, moves by today's amount.
     */
    List<Part> parts(ServiceDays days) {
        if (days == ServiceDays.EVERY_DAY || days.isEmpty()) return List.of(new Part(shiftSeconds(todayEpochDay), days));
        int firstDay = days.epochDays().findFirst().orElseThrow();
        Map<Integer, BitSet> daysByShift = new TreeMap<>();
        days.epochDays().forEach(day ->
                daysByShift.computeIfAbsent(shiftSeconds(day), shift -> new BitSet()).set(day - firstDay));
        if (daysByShift.size() == 1) return List.of(new Part(daysByShift.keySet().iterator().next(), days));
        return daysByShift.entrySet().stream()
                .map(entry -> new Part(entry.getKey(), ServiceDays.of(entry.getValue(), firstDay)))
                .toList();
    }

    /**
     * A trip's part on the reference clock: its times move by {@code shiftSeconds}, and a trip that would then leave
     * before midnight runs a day earlier, a day later in its times, so no time is negative.
     */
    static Part onReferenceClock(Part part, int firstDepartureSeconds) {
        if (firstDepartureSeconds + part.shiftSeconds() >= 0) return part;
        return new Part(part.shiftSeconds() + GtfsTime.SECONDS_PER_DAY, part.days().movedBack(1));
    }
}
