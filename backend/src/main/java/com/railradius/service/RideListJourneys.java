package com.railradius.service;

import com.railradius.dto.ReachableStation;
import com.railradius.dto.RideListJourneyRequest;
import com.railradius.dto.RidePosition;
import com.railradius.util.GtfsTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Builds a station's journey from the rides a browser's search found (#11), without searching. The browser names its
 * rides as positions in the store of the region's browser data it searched on, which the data's version names (#258);
 * they are moved by the region's ranges, checked to be a journey within the wait at changes on the store the server
 * serves now, and built like a stored result's ({@link CompactResult#journey}).
 */
@Component
@RequiredArgsConstructor
public class RideListJourneys {

    private final BrowserDataStore browserDataStore;
    private final SearchRateLimiter rateLimiter;
    private final JourneyLegBuilder legBuilder;
    private final TrackLines trackLines;
    // Only for its clock: which days are past
    private final TransitGraph graph;

    /**
     * The journey of the rides, to the station the last one alights at. Checked before the client is charged.
     *
     * @throws SearchRefusal if the version is not the served data's, the rides are no journey within the wait at
     *                       changes or ride a trip the mode doesn't (#280), the mode is the network reach (#281),
     *                       or the client's budget is too low
     */
    public Optional<ReachableStation> journey(SearchAdmission.Client client, RideListJourneyRequest request) {
        List<RidePosition> positions = request.getRides();
        if (positions == null || positions.isEmpty() || positions.size() > SearchOptions.MAX_TRANSFERS + 1) {
            throw SearchRefusal.invalid("A journey has 1 to " + (SearchOptions.MAX_TRANSFERS + 1) + " rides");
        }
        BrowserDataStore.ServedRegion servedRegion = browserDataStore.servedWithVersion(request.getVersion())
                .orElseThrow(() -> SearchRefusal.invalid("The timetable has changed, please search again"));
        ServedGraph served = servedRegion.served();
        TimetableStore store = served.store();
        List<CompactResult.Ride> rides = positions.stream()
                .map(position -> ride(store, servedRegion.region(), position)).toList();
        String startId = store.stations().id(store.station(rides.getFirst().boardEvent()));
        SearchOptions options = SearchOptions.of(startId, rides.size() - 1, request.getMinTransferMinutes(),
                request.getMaxTransferMinutes(), request.getMode(), request.getHorizon());
        if (!options.mode().hasTimes()) throw SearchRefusal.invalid("The network reach has no journeys by ride");
        if (rides.stream().anyMatch(ride -> !store.ridesIn(options.mode(), ride.trip()))) {
            throw SearchRefusal.invalid("A ride's trip is only in the theoretical network");
        }
        int durationMinutes = durationMinutes(store, rides, options);
        if (!client.admin()) rateLimiter.chargeLookup(client.ip());

        CompactResult.RideList rideList = CompactResult.rideList(store, rides, graph, options.horizon());
        String targetId = store.stations().id(store.station(rides.getLast().alightEvent()));
        return legBuilder.toReachableStation(served, targetId,
                CompactResult.journey(served.lines(), startId, rideList, durationMinutes))
                .map(station -> trackLines.addTo(station, served::station));
    }

    /**
     * The ride at the region's position in the store, if its trip is the region's and runs from its board event to
     * its later alight event.
     */
    private static CompactResult.Ride ride(TimetableStore store, StoreRegion region, RidePosition position) {
        if (position.getTrip() < 0 || position.getTrip() >= region.tripCount()) {
            throw SearchRefusal.invalid("A ride's trip does not exist");
        }
        int trip = region.firstTrip() + position.getTrip();
        int boardEvent = region.firstEvent() + position.getBoardEvent();
        int alightEvent = region.firstEvent() + position.getAlightEvent();
        if (boardEvent < store.firstEvent(trip) || alightEvent >= store.endEvent(trip)) {
            throw SearchRefusal.invalid("A ride's stops are not on its trip");
        }
        if (alightEvent <= boardEvent) throw SearchRefusal.invalid("A ride must alight after it boards");
        for (int event = boardEvent; event < alightEvent; event++) {
            if (!store.hasLeg(event)) throw SearchRefusal.invalid("A ride's trip does not run between its stops");
        }
        if (!store.access().mayBoard(boardEvent) || !store.access().mayAlight(alightEvent)) {
            throw SearchRefusal.invalid("A ride's train lets nobody on or off there");
        }
        return new CompactResult.Ride(trip, boardEvent, alightEvent);
    }

    /**
     * The journey's minutes as the search counts them: each ride's legs and the dwells between them, and each wait
     * at a change.
     *
     * @throws SearchRefusal if a ride does not board where the one before alights, within the wait at changes
     */
    private static int durationMinutes(TimetableStore store, List<CompactResult.Ride> rides, SearchOptions options) {
        int minutes = 0;
        CompactResult.Ride previous = null;
        for (CompactResult.Ride ride : rides) {
            if (previous != null) {
                if (store.station(previous.alightEvent()) != store.station(ride.boardEvent())) {
                    throw SearchRefusal.invalid("Each ride must board where the one before it alights");
                }
                int arrivalSeconds = store.arrivalSeconds(previous.alightEvent());
                int departureSeconds = store.departureSeconds(ride.boardEvent());
                if (!catches(arrivalSeconds, departureSeconds, options)) {
                    throw SearchRefusal.invalid("A wait at a change is outside the allowed wait");
                }
                minutes += GtfsTime.diffMinutes(arrivalSeconds, departureSeconds);
            }
            for (int legEvent = ride.boardEvent(); legEvent < ride.alightEvent(); legEvent++) {
                minutes += store.rideLegMinutes(ride.boardEvent(), legEvent);
            }
            previous = ride;
        }
        return minutes;
    }

    /** Whether the search boards the departure from the arrival: within the wait the same day or past midnight. */
    private static boolean catches(int arrivalSeconds, int departureSeconds, SearchOptions options) {
        int minWaitSeconds = options.minTransferMins() * GtfsTime.SECONDS_PER_MINUTE;
        int maxWaitSeconds = options.maxTransferMins() * GtfsTime.SECONDS_PER_MINUTE;
        int sameDayWaitSeconds = departureSeconds - arrivalSeconds;
        int overnightWaitSeconds = sameDayWaitSeconds + GtfsTime.SECONDS_PER_DAY;
        // Past midnight at most as long as diffMinutes counts as crossing it, so a journey's minutes count the wait
        int overnightMaxWaitSeconds = Math.min(maxWaitSeconds, GtfsTime.MAX_OVERNIGHT_GAP_SECONDS);
        return sameDayWaitSeconds >= minWaitSeconds && sameDayWaitSeconds <= maxWaitSeconds
                || overnightWaitSeconds >= minWaitSeconds
                && overnightWaitSeconds <= overnightMaxWaitSeconds;
    }
}
