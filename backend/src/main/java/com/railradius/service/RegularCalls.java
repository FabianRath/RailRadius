package com.railradius.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides which departures are regular for a trip that runs on few days itself, as works alter a regular train's times
 * or way for some days (#400). {@link TimetableStoreBuilder} takes a departure as regular if trains leave the station
 * at its time on enough days; a train moved by some minutes leaves at a time of its own, so where the trip's number
 * names one train, it is regular too where that train calls on enough days, at whatever times. A trip that starts where
 * its train hardly ever calls is a diverted one, and regular only there: it can leave another station in the same
 * minute as a train that has nothing to do with it.
 */
final class RegularCalls {

    private record Train(String source, String operator, String number) {}

    private RegularCalls() {}

    /** Sets or clears the bits of such trips' departures in {@code regular}, which has one per event. */
    static void mark(long[] regular, TimetableStore.Parts parts, List<MergedTrips.Trip> trips) {
        Map<Train, Map<Integer, TrainDays>> daysByStation = daysByStation(parts, trips);
        for (int trip = 0; trip < trips.size(); trip++) {
            MergedTrips.Trip rare = trips.get(trip);
            if (RareTrainFilter.runsOftenEnough(rare.days(), rare.minRunningDays())) continue;
            Map<Integer, TrainDays> stations = train(rare).map(daysByStation::get).orElse(null);
            if (stations == null) continue;
            int first = parts.tripFirstEvent()[trip];
            TrainDays atStart = stations.get(parts.evStation()[first]);
            boolean isDiverted = atStart.isOneTrain() && !atStart.isRegularTrain(rare.minRunningDays());
            for (int event = first; event < parts.tripFirstEvent()[trip + 1]; event++) {
                if (!hasLeg(parts, event)) continue;
                long bit = 1L << event;
                if (stations.get(parts.evStation()[event]).isRegularTrain(rare.minRunningDays())) {
                    regular[event / Long.SIZE] |= bit;
                } else if (isDiverted) {
                    regular[event / Long.SIZE] &= ~bit;
                }
            }
        }
    }

    /** On which days the trains of which a trip runs on few days leave each of their stations. */
    private static Map<Train, Map<Integer, TrainDays>> daysByStation(TimetableStore.Parts parts,
                                                                     List<MergedTrips.Trip> trips) {
        Set<Train> altered = new HashSet<>();
        for (MergedTrips.Trip trip : trips) {
            if (RareTrainFilter.runsOftenEnough(trip.days(), trip.minRunningDays())) continue;
            train(trip).ifPresent(altered::add);
        }
        Map<Train, Map<Integer, TrainDays>> daysByStation = new HashMap<>();
        for (int trip = 0; trip < trips.size(); trip++) {
            Optional<Train> train = train(trips.get(trip)).filter(altered::contains);
            if (train.isEmpty()) continue;
            Map<Integer, TrainDays> stations = daysByStation.computeIfAbsent(train.get(), key -> new HashMap<>());
            TrainDays days = TrainDays.of(trips.get(trip).days());
            for (int event = parts.tripFirstEvent()[trip]; event < parts.tripFirstEvent()[trip + 1]; event++) {
                if (hasLeg(parts, event)) stations.merge(parts.evStation()[event], days, TrainDays::and);
            }
        }
        return daysByStation;
    }

    private static boolean hasLeg(TimetableStore.Parts parts, int event) {
        return parts.evDepSec()[event] != TimetableStore.NO_LEG;
    }

    private static Optional<Train> train(MergedTrips.Trip trip) {
        TripInfo info = trip.info();
        return Optional.ofNullable(info.trainNumber())
                .map(number -> new Train(trip.source(), info.operator(), number));
    }
}
