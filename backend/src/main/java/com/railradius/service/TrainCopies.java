package com.railradius.service;

import com.railradius.service.CopyStops.Call;
import com.railradius.service.MergedTrips.Trip;
import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Makes one train of the copies that two feeds have of it, where {@link MergedTrips} can't as their times or stations
 * differ: a feed is late with its neighbour's changes, or ends the train at its border. Both would run on the same day,
 * and the search would show the faster one, however wrong.
 * <p>
 * Two trips of one train number ({@link TrainNumber}) are copies if they go the same way at about the same time
 * ({@link CopyPair}) and are of different feeds, one of which numbers trains as its neighbours do
 * ({@link TrainNumberFeeds}). On the days of both, the train has at each station the times of the feed at home there
 * ({@link FeedClaims}), else of the trip with more stops at home, whose names it also keeps; and the stops of both, but
 * for those on its way that a feed at home there doesn't know ({@link CopyStops}). Each copy keeps its other days. Two
 * that part at one end are two trains coupled on the way and stay two, as do those whose times don't fit together.
 * <p>
 * A trip abroad without a number, or with one of its feed's own, is left out on the days another feed has all of it in
 * a train of its own, to the minute, or without a number to three.
 */
@Slf4j
final class TrainCopies {

    // The through coaches of EN 407 are numbered 40407, and a feed can have the train under either number
    private static final Pattern THROUGH_COACHES = Pattern.compile("40([1-9]\\d\\d)");
    private static final TrainNumberFeeds NUMBER_FEEDS = FeedRules.APP.numberFeeds();
    private static final int NO_LEG = TimetableStore.NO_LEG;
    private static final int MAX_DAY_SHIFT = 1;
    private static final int SAME_SECONDS = GtfsTime.SECONDS_PER_MINUTE;
    // A trip without a number names no train of its own, so a stop a few minutes longer in the other feed is no reason
    // to keep it
    private static final int SAME_SECONDS_WITHOUT_NUMBER = 3 * GtfsTime.SECONDS_PER_MINUTE;

    private final FeedClaims claims;
    private final TripColumns columns = new TripColumns();
    private int pairsMadeOne;
    private int partsLeftOut;

    private TrainCopies(FeedClaims claims) {
        this.claims = claims;
    }

    /** The trips with the copies of a train made one: those left where they were, then the trains made of two. */
    static List<Trip> merged(List<Trip> trips, FeedClaims claims) {
        Map<String, List<Integer>> placesByNumber = new LinkedHashMap<>();
        for (int i = 0; i < trips.size(); i++) {
            String number = trips.get(i).isTheoretical() ? null : numberOf(trips.get(i));
            if (number != null) placesByNumber.computeIfAbsent(number, k -> new ArrayList<>()).add(i);
        }
        TrainCopies copies = new TrainCopies(claims);
        List<Trip> result = new ArrayList<>(trips);
        placesByNumber.values().forEach(places -> copies.mergeNumber(places, result));
        result.removeIf(Objects::isNull);
        copies.leaveOutPartsAbroad(result);
        result.removeIf(Objects::isNull);
        log.info("Copies of trains: {} pairs of trips of one number made one train, {} trips abroad left out on days "
                + "another feed has them", copies.pairsMadeOne, copies.partsLeftOut);
        return result;
    }

    private static String numberOf(Trip trip) {
        String number = ThroughTrainLinks.numberOf(trip);
        return number == null ? null : THROUGH_COACHES.matcher(number).replaceFirst("$1");
    }

    /** Puts null where a trip has no days left, and the trains made of two at the end. */
    private void mergeNumber(List<Integer> places, List<Trip> trips) {
        if (places.size() < 2) return;
        List<Integer> placeOfCopy = new ArrayList<>();
        List<TrainCopy> copies = new ArrayList<>();
        for (int place : places) {
            TrainCopy.of(trips.get(place), claims).ifPresent(copy -> {
                placeOfCopy.add(place);
                copies.add(copy);
            });
        }
        // A train made of two copies can have a third, so the list grows
        for (int i = 1; i < copies.size(); i++) {
            for (int j = 0; j < i && copies.get(i) != null; j++) {
                if (copies.get(j) != null && isOneNumbering(copies.get(i), copies.get(j))) mergePair(copies, i, j);
            }
        }
        for (int i = 0; i < copies.size(); i++) {
            Trip trip = copies.get(i) == null ? null : copies.get(i).trip();
            if (i < placeOfCopy.size()) trips.set(placeOfCopy.get(i), trip);
            else if (trip != null) trips.add(trip);
        }
    }

    private static boolean isOneNumbering(TrainCopy copy, TrainCopy other) {
        return Stream.of(copy, other).flatMap(one -> one.sources().stream()).anyMatch(NUMBER_FEEDS::contains);
    }

    private void mergePair(List<TrainCopy> copies, int i, int j) {
        boolean firstLeads = TrainCopy.BY_CLAIM.compare(copies.get(i), copies.get(j)) >= 0;
        int leading = firstLeads ? i : j;
        int other = firstLeads ? j : i;
        for (int dayShift = -MAX_DAY_SHIFT; dayShift <= MAX_DAY_SHIFT; dayShift++) {
            Optional<CopyPair> found = CopyPair.of(copies.get(leading), copies.get(other), dayShift);
            if (found.isEmpty()) continue;
            CopyPair pair = found.get();
            ServiceDays days = pair.days();
            boolean otherGoes = pair.isOtherPart(0);
            boolean leadingGoes = !otherGoes && pair.isLeadingPart(0);
            if (!otherGoes && !leadingGoes) {
                Optional<List<Call>> calls = isOfOneFeed(pair) ? Optional.empty() : new CopyStops(pair, claims).calls();
                if (calls.isEmpty()) continue;
                copies.add(madeOf(pair, calls.get(), days));
            }
            if (!otherGoes) copies.set(leading, pair.leading().without(days).orElse(null));
            if (!leadingGoes) copies.set(other, pair.other().without(days.movedLater(dayShift)).orElse(null));
            pairsMadeOne++;
            if (copies.get(leading) == null || copies.get(other) == null) return;
        }
    }

    private static boolean isOfOneFeed(CopyPair pair) {
        Set<String> sources = pair.leading().sources();
        return sources.size() == 1 && sources.equals(pair.other().sources());
    }

    /** Puts null where a trip has no days left. */
    private void leaveOutPartsAbroad(List<Trip> trips) {
        Map<Integer, TrainCopy> abroad = new LinkedHashMap<>();
        IntsByKey wanted = new IntsByKey();
        for (int i = 0; i < trips.size(); i++) {
            Trip trip = trips.get(i);
            Optional<TrainCopy> copy = trip.isTheoretical() || claims.isOnlyAtHome(trip)
                    ? Optional.empty() : TrainCopy.of(trip, claims);
            if (copy.isEmpty()) continue;
            abroad.put(i, copy.get());
            wanted.add(departure(trip, 0, 0), i);
        }
        IntsByKey leaving = new IntsByKey();
        for (int i = 0; i < trips.size(); i++) {
            for (int stop = 0; stop < trips.get(i).stopCount() - 1; stop++) {
                for (int minutesOff = -1; minutesOff <= 1; minutesOff++) {
                    long key = departure(trips.get(i), stop, minutesOff);
                    if (wanted.contains(key)) leaving.add(key, i);
                }
            }
        }
        abroad.forEach((place, copy) -> trips.set(place, withoutDaysOf(copy, place,
                leaving.get(departure(copy.trip(), 0, 0)), trips)));
    }

    /** A station with the minute of the day a trip leaves it, as the key of an {@link IntsByKey}. */
    private static long departure(Trip trip, int stop, int minutesLater) {
        int minute = Math.floorMod(trip.departureSeconds(stop) / GtfsTime.SECONDS_PER_MINUTE + minutesLater,
                GtfsTime.MINUTES_PER_DAY);
        return (long) trip.station(stop) << Integer.SIZE | minute;
    }

    /** The trip on the days on which none of the others has all of it, null if there is none. */
    private Trip withoutDaysOf(TrainCopy abroad, int place, int[] others, List<Trip> trips) {
        int maxSecondsOff = numberOf(abroad.trip()) == null ? SAME_SECONDS_WITHOUT_NUMBER : SAME_SECONDS;
        TrainCopy left = abroad;
        for (int at : others) {
            if (at == place || trips.get(at) == null) continue;
            Optional<TrainCopy> whole = TrainCopy.of(trips.get(at), claims)
                    .filter(copy -> standsFor(copy, abroad));
            if (whole.isEmpty()) continue;
            Integer stop = whole.get().stopByStation().get(abroad.trip().station(0));
            int dayShift = Math.round((float) (whole.get().departure(stop) - abroad.departure(0))
                    / GtfsTime.SECONDS_PER_DAY);
            Optional<CopyPair> pair = CopyPair.of(whole.get(), left, dayShift)
                    .filter(found -> found.isOtherPart(maxSecondsOff));
            if (pair.isEmpty()) continue;
            partsLeftOut++;
            Optional<TrainCopy> rest = left.without(pair.get().days().movedLater(dayShift));
            if (rest.isEmpty()) return null;
            left = rest.get();
        }
        return left.trip();
    }

    /** Whether the one may take the other's place: it is as much at home, and not a coupled train of the same feed. */
    private static boolean standsFor(TrainCopy whole, TrainCopy part) {
        if (whole.stopsAtHome() < part.stopsAtHome() || whole.sources().equals(part.sources())) return false;
        if (numberOf(part.trip()) == null) return true;
        return numberOf(whole.trip()) != null && !whole.sources().containsAll(part.sources());
    }

    private TrainCopy madeOf(CopyPair pair, List<Call> calls, ServiceDays days) {
        Trip leading = pair.leading().trip();
        Trip other = pair.other().trip();
        // Where the other copy brings the train from the day before, that is the day it runs
        int daysEarlier = calls.getFirst().departure() < 0 ? 1 : 0;
        int later = daysEarlier * GtfsTime.SECONDS_PER_DAY;
        int trip = columns.add(leading.tripId() + ThroughTrains.SAME_TRAIN_SEPARATOR + other.tripId(),
                info(leading, other, calls.getLast().station(), later), leading.routeName(), null,
                DataQuality.moreExact(leading.quality(), other.quality()).in(leading.qualityBits()),
                days.movedBack(daysEarlier));
        List<String> legRouteNames = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            Call call = calls.get(i);
            // The train's own ends have no leg, though a copy may come from further
            columns.addStop(call.station(), i == 0 ? NO_LEG : call.arrival() + later,
                    i == calls.size() - 1 ? NO_LEG : call.departure() + later, call.access());
            if (i < calls.size() - 1) legRouteNames.add(legRouteName(pair, call.station()));
        }
        if (legRouteNames.stream().anyMatch(name -> !Objects.equals(name, leading.routeName()))) {
            columns.setLegRouteNames(trip, legRouteNames);
        }
        return TrainCopy.of(new Trip(columns, trip, Math.min(leading.minRunningDays(), other.minRunningDays())),
                claims).orElseThrow();
    }

    /** The leading copy's names, with the other's direction where that one goes further. */
    private static TripInfo info(Trip leading, Trip other, int lastStation, int secondsLater) {
        TripInfo info = leading.info();
        String headsign = lastStation == leading.lastStation() ? info.headsign() : other.info().headsign();
        return new TripInfo(info.trainNumber() == null ? other.info().trainNumber() : info.trainNumber(), headsign,
                info.operator(), info.earlier().stream().map(part -> new TripInfo.EarlierHeadsign(
                        part.endSeconds() + secondsLater, part.headsign())).toList());
    }

    private static String legRouteName(CopyPair pair, int station) {
        Integer stop = pair.leading().stopByStation().get(station);
        if (stop != null && pair.leading().hasLegFrom(stop)) {
            return pair.leading().trip().columns().legRouteName(pair.leading().trip().index(), stop);
        }
        Trip other = pair.other().trip();
        return other.columns().legRouteName(other.index(), pair.other().stopByStation().get(station));
    }
}
