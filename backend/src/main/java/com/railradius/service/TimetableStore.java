package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The search's static data in flat arrays (S17), built by {@link TimetableStoreBuilder}. It does without an object
 * per trip, stop or departure, and without strings except in packed tables.
 * <p>
 * A trip's stops are events {@code tripFirstEvent[trip]} up to {@code tripFirstEvent[trip + 1]}, numbered across all
 * trips. Event e leaves its station at {@code evDepSec[e]} towards event e + 1, or has no leg there
 * ({@link #NO_LEG}, also on a trip's last stop); it arrives at {@code evArrSec[e]}, {@link #NO_LEG} on the first stop
 * and after a missing leg. A station's departures are positions {@code depStart[station]} up to
 * {@code depStart[station + 1]} of {@code depEvent}, by departure time, equal times in event order
 * (trip order, then stop order).
 */
final class TimetableStore {

    private static final int BITS_PER_WORD = Long.SIZE;
    static final int NO_ROUTE_NAME = StringTable.NONE;
    /** Departure or arrival seconds of an event without a leg there. */
    static final int NO_LEG = TripColumns.NO_LEG;

    /**
     * What a store is built of and keeps ({@link TimetableStoreBuilder}), except what it derives itself;
     * tripQuality as {@link DataQuality#bits}.
     */
    record Parts(StationTable stations, int[] tripFirstEvent, int[] evStation, int[] evDepSec, int[] evArrSec,
                 EventAccess access, DayPatterns dayPatterns, int[] tripDayPattern, byte[] tripQuality,
                 PackedStrings routeNames, int[] tripRouteName, PackedStrings tripIds, int[] depStart,
                 int[] depEvent) {}

    private final Parts data;
    private final long[] regularDeparture;
    private final ChangeTimes changeTimes;
    // Derived from the trips' feeds and days, unless the trips have no IDs
    private final FeedEnds feedEnds;
    // Derived: per station, how many stations its trips run to without a stop between
    private final int[] nextStationCount;
    // Derived: per station, how many trips stop there
    private final int[] stoppingTripCount;
    // Derived: the same two counts over the theoretical trips only, which those leave out (#280)
    private final StationCounts theoreticalCounts;

    private TimetableStore(Parts data, long[] regularDeparture, FeedEnds feedEnds) {
        this.data = data;
        this.regularDeparture = regularDeparture;
        this.feedEnds = feedEnds;
        this.changeTimes = ChangeTimes.none(data.stations().size(), data.evStation().length);
        StationCounts counts = StationCounts.of(data);
        this.nextStationCount = counts.nextStationCount();
        this.stoppingTripCount = counts.stoppingTripCount();
        this.theoreticalCounts = StationCounts.ofTheoretical(data);
    }

    private TimetableStore(TimetableStore other, ChangeTimes changeTimes) {
        this.data = other.data;
        this.regularDeparture = other.regularDeparture;
        this.changeTimes = changeTimes;
        this.feedEnds = other.feedEnds;
        this.nextStationCount = other.nextStationCount;
        this.stoppingTripCount = other.stoppingTripCount;
        this.theoreticalCounts = other.theoreticalCounts;
    }

    /** The same trips, with these change times. */
    TimetableStore withChangeTimes(ChangeTimes times) {
        return new TimetableStore(this, times);
    }

    ChangeTimes changeTimes() {
        return changeTimes;
    }

    /** Its size in words and numbers, for the log. */
    String summary() {
        return String.format("%d trips, %d stop events, %d stations, %d day patterns, %.1f MB", tripCount(),
                eventCount(), data.stations().size(), data.dayPatterns().size(), sizeBytes() / 1e6);
    }

    /** A store without trips or stations, what the app searches before a load. */
    static TimetableStore empty() {
        int[] none = {};
        int[] zero = {0};
        PackedStrings noStrings = PackedStrings.of(List.of());
        return of(new Parts(StationTable.of(List.of()), zero, none, none, none, EventAccess.allOpen(0),
                new DayPatterns.Builder().build(), none, new byte[0], noStrings, none, noStrings, zero, none),
                new long[0]);
    }

    /** A store of the parts with {@link #isRegularDeparture} of each event e as bit e % 64 of word e / 64. */
    static TimetableStore of(Parts parts, long[] regularDeparture) {
        return of(parts, regularDeparture,
                FeedEnds.of(parts.tripIds(), parts.tripDayPattern(), parts.dayPatterns()));
    }

    /** As {@link #of(Parts, long[])}, with ends that trips without IDs can't tell. */
    static TimetableStore of(Parts parts, long[] regularDeparture, FeedEnds feedEnds) {
        return new TimetableStore(parts, regularDeparture, feedEnds);
    }

    /** Reads what {@link #writeTo} wrote. */
    static TimetableStore readFrom(BinaryBlocks.Reader in) throws IOException {
        Parts parts = new Parts(StationTable.readFrom(in), in.ints(), in.ints(), in.ints(), in.ints(),
                new EventAccess(in.longs(), in.longs()), DayPatterns.readFrom(in), in.ints(), in.bytes(),
                PackedStrings.readFrom(in), in.ints(), PackedStrings.readFrom(in), in.ints(), in.ints());
        long[] regularDeparture = in.longs();
        return of(parts, regularDeparture).withChangeTimes(ChangeTimes.readFrom(in));
    }

    /**
     * The parts in {@link Parts} order, then the regular departures, which a store without past days can't derive
     * ({@link PastDays}), then the change times.
     */
    void writeTo(BinaryBlocks.Writer out) throws IOException {
        data.stations().writeTo(out);
        out.ints(data.tripFirstEvent());
        out.ints(data.evStation());
        out.ints(data.evDepSec());
        out.ints(data.evArrSec());
        out.longs(data.access().noBoarding());
        out.longs(data.access().noAlighting());
        data.dayPatterns().writeTo(out);
        out.ints(data.tripDayPattern());
        out.bytes(data.tripQuality());
        data.routeNames().writeTo(out);
        out.ints(data.tripRouteName());
        data.tripIds().writeTo(out);
        out.ints(data.depStart());
        out.ints(data.depEvent());
        out.longs(regularDeparture);
        changeTimes.writeTo(out);
    }

    /**
     * What the Rust engine derives its own store from (#273), not copied: the stations' count, the trips' events,
     * the events' stations, times and access, the trips' day patterns and qualities, the regular departures, the
     * change times and the timetables' ends.
     */
    record SearchColumns(int stationCount, int[] tripFirstEvent, int[] evStation, int[] evDepSec, int[] evArrSec,
                         EventAccess access, DayPatterns.Columns dayPatterns, int[] tripDayPattern, byte[] tripQuality,
                         long[] regularDeparture, ChangeTimes changeTimes, FeedEnds feedEnds) {}

    SearchColumns searchColumns() {
        return new SearchColumns(data.stations().size(), data.tripFirstEvent(), data.evStation(), data.evDepSec(),
                data.evArrSec(), data.access(), data.dayPatterns().columns(), data.tripDayPattern(),
                data.tripQuality(), regularDeparture, changeTimes, feedEnds);
    }

    FeedEnds feedEnds() {
        return feedEnds;
    }

    StationTable stations() {
        return data.stations();
    }

    DayPatterns dayPatterns() {
        return data.dayPatterns();
    }

    int tripCount() {
        return data.tripFirstEvent().length - 1;
    }

    int eventCount() {
        return data.evStation().length;
    }

    int firstEvent(int trip) {
        return data.tripFirstEvent()[trip];
    }

    /** One past the trip's last event. */
    int endEvent(int trip) {
        return data.tripFirstEvent()[trip + 1];
    }

    /**
     * The trip of the event. Searched, not stored: an int per event would take about 26 MB on the full data. Every
     * trip has events, so no two entries of tripFirstEvent are equal.
     */
    int tripOf(int event) {
        int found = Arrays.binarySearch(data.tripFirstEvent(), event);
        return found >= 0 ? found : -found - 2;
    }

    int station(int event) {
        return data.evStation()[event];
    }

    int departureSeconds(int event) {
        return data.evDepSec()[event];
    }

    int arrivalSeconds(int event) {
        return data.evArrSec()[event];
    }

    /** Whether the trip runs on from this event to the next. */
    boolean hasLeg(int event) {
        return data.evDepSec()[event] != NO_LEG;
    }

    /** Where passengers may board and leave, by event. */
    EventAccess access() {
        return data.access();
    }

    /** Minutes from leaving this event to arriving at the trip's next one, at least 0. Needs {@link #hasLeg}. */
    private int legMinutes(int event) {
        return Math.max(0, GtfsTime.diffMinutes(data.evDepSec()[event], data.evArrSec()[event + 1]));
    }

    /**
     * Minutes a ride boarded at boardEvent adds over the leg leaving legEvent: the dwell before it, unless it boards
     * there, and the leg's run time, both at least 0. Needs {@link #hasLeg}.
     */
    int rideLegMinutes(int boardEvent, int legEvent) {
        // A dwell needs an arrival: the first stop and a stop after a missing leg have none
        int dwellMinutes = legEvent > boardEvent && data.evArrSec()[legEvent] != NO_LEG
                ? Math.max(0, GtfsTime.diffMinutes(data.evArrSec()[legEvent], data.evDepSec()[legEvent])) : 0;
        return dwellMinutes + legMinutes(legEvent);
    }

    /** Whether the trip may be ridden away from this event ({@link TimetableStoreBuilder}). */
    boolean isRegularDeparture(int event) {
        return (regularDeparture[event / BITS_PER_WORD] & 1L << event) != 0;
    }

    int dayPattern(int trip) {
        return data.tripDayPattern()[trip];
    }

    DataQuality quality(int trip) {
        return DataQuality.ofBits(data.tripQuality()[trip]);
    }

    /** The trip's byte: its {@link DataQuality} tier and whether it is theoretical. */
    byte qualityBits(int trip) {
        return data.tripQuality()[trip];
    }

    /** Whether a search in this mode rides the trip ({@link NetworkMode#rides}). */
    boolean ridesIn(NetworkMode mode, int trip) {
        return mode.rides(data.tripQuality()[trip]);
    }

    /**
     * Whether the trip's days are estimated rather than published per date: by its tier ({@link
     * DataQuality#isEstimated}), or as a theoretical trip, whose rolling calendar's dates are made up (#280).
     */
    boolean isEstimated(int trip) {
        return quality(trip).isEstimated() || DataQuality.isTheoretical(data.tripQuality()[trip]);
    }

    /** The kept trip's ID ({@link MergedTrips}); the IDs of the trips merged into it are not kept. */
    String tripId(int trip) {
        return data.tripIds().get(trip);
    }

    Optional<String> routeName(int trip) {
        int name = data.tripRouteName()[trip];
        return name == NO_ROUTE_NAME ? Optional.empty() : Optional.of(data.routeNames().get(name));
    }

    /** How many stations the station's trips run to without a stop between; 0 if no trip leaves it. */
    int nextStationCount(int station) {
        return nextStationCount[station];
    }

    /** {@link #nextStationCount(int)} of the station with this ID; 0 for an unknown one. */
    int nextStationCount(String stopId) {
        return data.stations().indexOf(stopId).stream().map(this::nextStationCount).findFirst().orElse(0);
    }

    /**
     * How many trips the mode rides stop at the station, each once even if it stops there twice; 0 if none. The two
     * counts add up, as no trip is both live and theoretical.
     */
    int stoppingTripCount(int station, NetworkMode mode) {
        int live = stoppingTripCount[station];
        return mode == NetworkMode.LIVE ? live : live + theoreticalCounts.stoppingTripCount()[station];
    }

    /** {@link #nextStationCount(int)} over the theoretical trips only (#280). */
    int theoreticalNextStationCount(int station) {
        return theoreticalCounts.nextStationCount()[station];
    }

    /** First position of the station's departures. */
    int departuresStart(int station) {
        return data.depStart()[station];
    }

    /** One past the last position of the station's departures. */
    int departuresEnd(int station) {
        return data.depStart()[station + 1];
    }

    int departureEventAt(int position) {
        return data.depEvent()[position];
    }

    private int departureSecondsAt(int position) {
        return data.evDepSec()[data.depEvent()[position]];
    }

    /** The position of the station's first departure at or after departureSeconds. */
    private int firstDepartureAt(int station, int departureSeconds) {
        int low = data.depStart()[station];
        int high = data.depStart()[station + 1];
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (departureSecondsAt(mid) < departureSeconds) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    /**
     * The days of a ride boarded at boardEvent and left at alightEvent of one trip: its trip's and those of every trip
     * that leaves the board station at the same time and, at its first later stop there, reaches the alight station
     * at the same time, if passengers may board and leave it there. Feeds publish one train as several trips with
     * different days (NS: train 9535 as 7 trips, one stop ID apart), so they count as one for the journey's days. Only
     * the trips the mode rides count: an expired feed's made-up days are not the live train's; and only those of the
     * trip's {@link ClockPhase}: another train has its times in another one (#395).
     */
    ServiceDays rideDays(int boardEvent, int alightEvent, NetworkMode mode) {
        int trip = tripOf(boardEvent);
        ServiceDays days = data.dayPatterns().days(data.tripDayPattern()[trip]);
        int boardStation = data.evStation()[boardEvent];
        int departure = data.evDepSec()[boardEvent];
        for (int position = firstDepartureAt(boardStation, departure);
             position < data.depStart()[boardStation + 1] && departureSecondsAt(position) == departure; position++) {
            int twin = data.depEvent()[position];
            if (data.access().mayBoard(twin)
                    && arrivesLike(twin, data.evStation()[alightEvent], data.evArrSec()[alightEvent])
                    && ridesIn(mode, tripOf(twin))
                    && DataQuality.phaseBits(data.tripQuality()[tripOf(twin)])
                            == DataQuality.phaseBits(data.tripQuality()[trip])) {
                days = days.union(data.dayPatterns().days(data.tripDayPattern()[tripOf(twin)]));
            }
        }
        return days;
    }

    /** Estimated bytes of the store's arrays and strings. */
    private long sizeBytes() {
        long intArrays = (long) data.tripFirstEvent().length + data.evStation().length + data.evDepSec().length
                + data.evArrSec().length + data.tripDayPattern().length + data.tripRouteName().length
                + data.depStart().length + data.depEvent().length + nextStationCount.length
                + stoppingTripCount.length + 2L * data.stations().size() + data.access().noBoarding().length * 4L;
        return intArrays * Integer.BYTES + data.tripQuality().length
                + (long) (regularDeparture.length + changeTimes.checkInDepartures().length) * Long.BYTES
                + changeTimes.stationMinutes().length + changeTimes.checkInMinutes().length
                + data.stations().sizeBytes()
                + data.dayPatterns().sizeBytes() + data.routeNames().sizeBytes() + data.tripIds().sizeBytes();
    }

    private boolean arrivesLike(int departureEvent, int station, int arrivalSeconds) {
        int end = endEvent(tripOf(departureEvent));
        for (int event = departureEvent + 1; event < end && hasLeg(event - 1); event++) {
            if (data.evStation()[event] == station) {
                return data.evArrSec()[event] == arrivalSeconds && data.access().mayAlight(event);
            }
        }
        return false;
    }
}
