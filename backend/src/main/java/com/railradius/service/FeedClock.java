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
import java.time.ZonedDateTime;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.zip.ZipFile;

/**
 * Moves a feed's times from its own clock, its {@code agency_timezone}, onto the reference clock on which the times of
 * all feeds are compared (#242). The reference clock is {@link #REFERENCE_ZONE}: most feeds use it, so their times
 * stay as they are, and every zone of the EU rules changes to summer time at the same instant, so a European feed's
 * times move by the same amount on every day. A zone that changes on other days or never (Turkey, China) moves by
 * different amounts before and after a change of either clock, so its trips are split by the amount. In the night of a
 * change the first departure decides, for European feeds too.
 */
@Slf4j
final class FeedClock {

    static final ZoneId REFERENCE_ZONE = ZoneId.of("Europe/Berlin");

    // GTFS counts a service day's times from noon minus 12 h
    private static final int HOURS_BEFORE_NOON = 12;
    // A power of two with room for the days of any feed
    private static final int DAYS_KEPT = 1 << 12;

    /** The clock of a feed without a usable {@code agency_timezone}: its times are taken as reference times. */
    static final FeedClock REFERENCE = new FeedClock(REFERENCE_ZONE, 0);

    /** The days, on the reference clock, of a trip whose times move by {@code shiftSeconds}. */
    record Part(int shiftSeconds, ServiceDays days) {}

    private final ZoneId zone;
    // The day whose amount a trip without calendar days moves by
    private final int todayEpochDay;
    // What shiftSeconds and isNearClockChange found for a day, in the slot of its lowest bits
    private final int[] keptDay = new int[DAYS_KEPT];
    private final boolean[] isKept = new boolean[DAYS_KEPT];
    private final int[] keptShift = new int[DAYS_KEPT];
    private final boolean[] keptNearClockChange = new boolean[DAYS_KEPT];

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
            while (csv.next()) {
                String zoneId = csv.text(zoneCol);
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
        return keptShift[slotOf(epochDay)];
    }

    /** The slot of the day in the kept columns, filled if it is not there. */
    private int slotOf(int epochDay) {
        int slot = epochDay & DAYS_KEPT - 1;
        if (keptDay[slot] == epochDay && isKept[slot]) return slot;
        Instant noon = noon(zone, epochDay).toInstant();
        keptShift[slot] = REFERENCE_ZONE.getRules().getOffset(noon).getTotalSeconds()
                - zone.getRules().getOffset(noon).getTotalSeconds();
        keptNearClockChange[slot] = changesNear(zone, epochDay) || changesNear(REFERENCE_ZONE, epochDay);
        keptDay[slot] = epochDay;
        isKept[slot] = true;
        return slot;
    }

    /**
     * The days of a trip that first leaves at {@code firstDepartureSeconds} on the reference clock, grouped by how far
     * its times move, by ascending amount: one part for a trip whose amount never changes. Where it would then leave
     * before midnight it runs a day earlier, so no time is negative. A service without days, or
     * {@link ServiceDays#EVERY_DAY}, moves by today's amount.
     */
    List<Part> parts(ServiceDays days, int firstDepartureSeconds) {
        if (days == ServiceDays.EVERY_DAY || days.isEmpty()) {
            Move move = move(todayEpochDay, firstDepartureSeconds);
            return List.of(new Part(move.shiftSeconds(), days.movedBack(todayEpochDay - move.referenceDay())));
        }
        int dayBeforeFirst = days.firstEpochDay() - 1;
        Map<Integer, BitSet> daysByShift = new TreeMap<>();
        boolean dayEarlier = false;
        for (int day = days.firstEpochDay(); day != ServiceDays.NO_DAY; day = days.nextEpochDay(day + 1)) {
            Move move = move(day, firstDepartureSeconds);
            daysByShift.computeIfAbsent(move.shiftSeconds(), k -> new BitSet())
                    .set(move.referenceDay() - dayBeforeFirst);
            dayEarlier |= move.referenceDay() < day;
        }
        if (daysByShift.size() == 1 && !dayEarlier) {
            return List.of(new Part(daysByShift.keySet().iterator().next(), days));
        }
        return daysByShift.entrySet().stream()
                .map(entry -> new Part(entry.getKey(), ServiceDays.of(entry.getValue(), dayBeforeFirst)))
                .toList();
    }

    private boolean isNearClockChange(int epochDay) {
        return keptNearClockChange[slotOf(epochDay)];
    }

    /** How far a service day's times move, and its day on the reference clock: the same or the one before. */
    private record Move(int shiftSeconds, int referenceDay) {}

    /**
     * Where a clock changes around the day, the first departure decides: its time on the feed's clock is meant, and the
     * reference clock may change before or after it.
     */
    private Move move(int epochDay, int firstDepartureSeconds) {
        if (zone.equals(REFERENCE_ZONE)) return new Move(0, epochDay);
        if (!isNearClockChange(epochDay)) {
            int shift = shiftSeconds(epochDay);
            return firstDepartureSeconds + shift >= 0 ? new Move(shift, epochDay)
                    : new Move(shift + GtfsTime.SECONDS_PER_DAY, epochDay - 1);
        }
        Instant departure = LocalDate.ofEpochDay(epochDay).atStartOfDay().plusSeconds(firstDepartureSeconds)
                .atZone(zone).toInstant();
        int referenceDay = departure.isBefore(startOfReferenceDay(epochDay)) ? epochDay - 1 : epochDay;
        int referenceSeconds = (int) Duration.between(startOfReferenceDay(referenceDay), departure).toSeconds();
        return new Move(referenceSeconds - firstDepartureSeconds, referenceDay);
    }

    private static Instant startOfReferenceDay(int epochDay) {
        return noon(REFERENCE_ZONE, epochDay).minusHours(HOURS_BEFORE_NOON).toInstant();
    }

    /** Whether the zone's clocks change between the day before and the day after next, when a trip may still leave. */
    private static boolean changesNear(ZoneId zone, int epochDay) {
        return !noon(zone, epochDay - 1).getOffset().equals(noon(zone, epochDay + 2).getOffset());
    }

    private static ZonedDateTime noon(ZoneId zone, int epochDay) {
        return LocalDate.ofEpochDay(epochDay).atTime(LocalTime.NOON).atZone(zone);
    }
}
