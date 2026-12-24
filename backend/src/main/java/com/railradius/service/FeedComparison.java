package com.railradius.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A new version of a feed against the one in use, over the next 4 weeks.
 *
 * @param trainDaysBefore    the trains the version in use has ahead, each counted on each of its days
 * @param lostStations       names of the stations in the feed's home country it no longer serves
 * @param lostAbroad         how many it no longer serves elsewhere, where another country's feed serves them
 * @param movedStations      how many stations have a position over 500 m from the one before
 * @param departuresShare    the departures at stations after against before, by train days: trips can lose their stops
 * @param sameTimesShare     the share of the departures found again at the same time
 * @param shiftOfAll         the clock shift that finds the most departures again: of a feed whose whole clock is wrong
 * @param shiftOfChanged     the same for the departures not found again at their time: of a feed with some trains
 *                           wrong. In a feed that runs every hour neither shows in the other
 * @param brokenTripsShare   how much more of the trips lack their stops or their days
 */
record FeedComparison(int trainDaysBefore, int trainDaysAfter, int stationsBefore, int stationsAfter,
                      List<String> lostStations, int lostAbroad, int movedStations, int gainedStations,
                      double idsKeptShare, double departuresShare, double sameTimesShare, Shift shiftOfAll,
                      Shift shiftOfChanged, double brokenTripsShare) {

    /** The share of all departures that are found again {@code minutes} later (or earlier). */
    record Shift(int minutes, double share) {

        private static Shift most(Map<Long, Integer> gone, Map<Long, Integer> added, double departures) {
            Shift most = new Shift(0, 0);
            for (int minutes = -MAX_SHIFT_MINUTES; minutes <= MAX_SHIFT_MINUTES; minutes += SHIFT_STEP_MINUTES) {
                if (minutes == 0) continue;
                double share = FeedProfile.movedTrainDays(gone, added, minutes) / departures;
                if (share > most.share) most = new Shift(minutes, share);
            }
            return most;
        }
    }

    // Feeds go wrong by whole hours (time zone, summer time), or half ones (India, Adelaide)
    private static final int SHIFT_STEP_MINUTES = 30;
    private static final int MAX_SHIFT_MINUTES = 12 * 60;

    static FeedComparison of(FeedProfile before, FeedProfile after, LocalDate today, CountryLocator countries) {
        Map<Boolean, List<String>> lostByHome = lostByHome(before, after, countries);
        Map<Long, Integer> gone = before.departuresMissingIn(after);
        Map<Long, Integer> added = after.departuresMissingIn(before);
        double departures = Math.max(1, before.departureCount());
        double goneTrainDays = gone.values().stream().mapToLong(Integer::longValue).sum();
        return new FeedComparison(before.timespan().trains(today, FeedProfile.DAYS),
                after.timespan().trains(today, FeedProfile.DAYS),
                before.stations().size(), after.stations().size(),
                lostByHome.get(true), lostByHome.get(false).size(),
                (int) ServedPlace.movedCount(before.stations(), after.stations()),
                ServedPlace.lost(after.stations(), before.stations()).size(),
                before.shareOfIdsKeptIn(after), after.departureCount() / departures,
                1 - goneTrainDays / departures, Shift.most(before.departures(), after.departures(), departures),
                Shift.most(gone, added, departures),
                after.brokenTripsShare() - before.brokenTripsShare());
    }

    /** The names of the lost stations, by whether they lie where most of the feed's stations do. */
    private static Map<Boolean, List<String>> lostByHome(FeedProfile before, FeedProfile after,
                                                         CountryLocator countries) {
        Map<Optional<String>, Long> stationsByCountry = before.stations().stream()
                .collect(Collectors.groupingBy(station -> country(station, countries), Collectors.counting()));
        Optional<String> home = stationsByCountry.entrySet().stream().max(Map.Entry.comparingByValue())
                .flatMap(Map.Entry::getKey);
        return ServedPlace.lost(before.stations(), after.stations()).stream()
                .collect(Collectors.partitioningBy(station -> country(station, countries).equals(home),
                        Collectors.mapping(ServedPlace::name, Collectors.toList())));
    }

    private static Optional<String> country(ServedPlace station, CountryLocator countries) {
        return countries.countryAt(station.latitude(), station.longitude());
    }

    int trainsPerDayBefore() {
        return Math.round((float) trainDaysBefore / FeedProfile.DAYS);
    }

    int trainsPerDayAfter() {
        return Math.round((float) trainDaysAfter / FeedProfile.DAYS);
    }
}
