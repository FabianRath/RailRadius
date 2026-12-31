package com.railradius.service;

import com.railradius.util.GtfsTime;
import lombok.With;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A new store against the served one: what {@link FeedGate} can't see in one feed, such as a zip that did not load,
 * stations that no longer merge, or journeys that got much slower.
 *
 * @param problems            why the new store must not be deployed without a look; empty if it may
 * @param cityStationsMissing the stations of cities.txt that the new store lacks (#423)
 */
record StoreComparison(List<String> problems, List<ServedPlace> lostStations, List<ServedPlace> gainedStations,
                       List<String> splits, List<String> fusions, List<FeedChange> feedChanges,
                       List<StartChange> starts, List<JourneyChange> slower, List<JourneyChange> faster,
                       @With List<String> cityStationsMissing) {

    private static final double MIN_FEED_TRAINS_SHARE = 0.7;
    private static final int MIN_FEED_TRAINS_LOST = 5;
    private static final double MAX_LOST_STATIONS_SHARE = 0.02;
    // A healthy refresh of all feeds split 25, mostly Norwegian stations by the stops of replacement buses
    private static final int MAX_SPLITS = 50;
    private static final double MIN_REACH_SHARE = 0.9;
    private static final double MAX_MUCH_SLOWER_SHARE = 0.4;
    private static final int MUCH_SLOWER_MINUTES = 60;
    // Journeys are shown to stations many trains stop at, one per start and direction
    private static final int BUSY_STATIONS = 400;
    private static final int PERCENT = 100;

    /** A feed's trains a day, before and after. */
    record FeedChange(String source, int trainsBefore, int trainsAfter) {}

    /** The stations reached from a sample start, and the share of them that takes over an hour longer. */
    record StartChange(String name, int reachedBefore, int reachedAfter, double muchSlowerShare) {}

    record JourneyChange(String from, String to, int minutesBefore, int minutesAfter) {

        String text() {
            return from + " to " + to + ": " + GtfsTime.formatDuration(minutesBefore) + ", now "
                    + GtfsTime.formatDuration(minutesAfter);
        }
    }

    /**
     * @param feeds   the sources of the zips the new store was built from
     * @param moved   old station ID -> new one, for the starts whose ID changed
     */
    static StoreComparison of(StoreSummary before, StoreSummary after, Collection<String> feeds,
                              Map<String, String> moved) {
        List<String> problems = new ArrayList<>();
        List<FeedChange> feedChanges = feedChanges(before, after, feeds, problems);
        List<ServedPlace> lost = busiestFirst(
                ServedPlace.lost(before.stations().values(), after.stations().values()), before);
        List<ServedPlace> gained = busiestFirst(
                ServedPlace.lost(after.stations().values(), before.stations().values()), after);
        if (lost.size() > MAX_LOST_STATIONS_SHARE * before.stations().size()) {
            problems.add(lost.size() + " of " + before.stations().size() + " stations are gone");
        }
        List<String> splits = crowded(before, after);
        if (splits.size() > MAX_SPLITS) {
            problems.add(splits.size() + " stations now have a second one of the same name next to them");
        }
        List<StartChange> starts = new ArrayList<>();
        List<JourneyChange> slower = new ArrayList<>();
        List<JourneyChange> faster = new ArrayList<>();
        Set<String> busy = busyStations(before);
        before.minutesByStart().forEach((startId, minutesBefore) -> {
            // The trains of its feed have run out
            if (!before.stations().containsKey(startId)) return;
            Map<String, Integer> minutesAfter =
                    after.minutesByStart().getOrDefault(moved.getOrDefault(startId, startId), Map.of());
            StartChange start = startChange(before.stations().get(startId).name(), minutesBefore, minutesAfter);
            starts.add(start);
            checkStart(start, problems);
            List<JourneyChange> journeys = minutesBefore.entrySet().stream()
                    .filter(entry -> busy.contains(entry.getKey()) && minutesAfter.containsKey(entry.getKey()))
                    .map(entry -> new JourneyChange(start.name(), before.stations().get(entry.getKey()).name(),
                            entry.getValue(), minutesAfter.get(entry.getKey())))
                    .sorted(Comparator.comparingInt(journey -> journey.minutesBefore() - journey.minutesAfter()))
                    .toList();
            if (journeys.isEmpty()) return;
            JourneyChange most = journeys.getFirst();
            if (most.minutesAfter() - most.minutesBefore() > MUCH_SLOWER_MINUTES) slower.add(most);
            JourneyChange least = journeys.getLast();
            if (least.minutesBefore() - least.minutesAfter() > MUCH_SLOWER_MINUTES) faster.add(least);
        });
        return new StoreComparison(problems, lost, gained, splits, crowded(after, before), feedChanges, starts,
                slower, faster, List.of());
    }

    /** A comparison that could not be made, which holds the new store like any other problem. */
    static StoreComparison notCompared(String problem) {
        return new StoreComparison(List.of(problem), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of());
    }

    private static List<FeedChange> feedChanges(StoreSummary before, StoreSummary after, Collection<String> feeds,
                                                List<String> problems) {
        List<FeedChange> changes = new ArrayList<>();
        Set<String> sources = new TreeSet<>(before.trainsByFeed().keySet());
        sources.addAll(after.trainsByFeed().keySet());
        // Also a new feed that did not load, which neither store has a train of
        sources.addAll(feeds);
        for (String source : sources) {
            int trainsBefore = before.trainsByFeed().getOrDefault(source, 0);
            int trainsAfter = after.trainsByFeed().getOrDefault(source, 0);
            changes.add(new FeedChange(source, trainsBefore, trainsAfter));
            if (trainsAfter >= MIN_FEED_TRAINS_SHARE * trainsBefore
                    || trainsBefore - trainsAfter < MIN_FEED_TRAINS_LOST && trainsAfter > 0) continue;
            problems.add("feed " + source + (feeds.contains(source) ? "" : " (no zip)") + " has " + trainsAfter
                    + " trains a day in the store, before " + trainsBefore);
        }
        return changes;
    }

    /** Stations of {@code before} that have more stations of a like name around them in {@code after}. */
    private static List<String> crowded(StoreSummary before, StoreSummary after) {
        PointGrid<ServedPlace> gridBefore = ServedPlace.grid(before.stations().values());
        PointGrid<ServedPlace> gridAfter = ServedPlace.grid(after.stations().values());
        Map<String, String> crowded = new TreeMap<>();
        for (ServedPlace station : before.stations().values()) {
            List<ServedPlace> now = sameNamed(station, gridAfter);
            if (now.size() > 1 && now.size() > sameNamed(station, gridBefore).size()) {
                crowded.put(String.join(" + ", now.stream().map(ServedPlace::id).sorted().toList()), station.name());
            }
        }
        return crowded.entrySet().stream().map(entry -> entry.getValue() + " (" + entry.getKey() + ")").toList();
    }

    private static List<ServedPlace> sameNamed(ServedPlace station, PointGrid<ServedPlace> grid) {
        return grid.near(station.latitude(), station.longitude()).stream()
                .filter(other -> station.metersTo(other) <= ServedPlace.SAME_PLACE_METERS
                        && station.isNamedLike(other))
                .toList();
    }

    private static List<ServedPlace> busiestFirst(List<ServedPlace> stations, StoreSummary store) {
        return stations.stream()
                .sorted(Comparator.comparingInt(station -> -store.trainsAtStation().get(station.id())))
                .toList();
    }

    private static Set<String> busyStations(StoreSummary store) {
        return new HashSet<>(store.trainsAtStation().entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(BUSY_STATIONS).map(Map.Entry::getKey).toList());
    }

    private static StartChange startChange(String name, Map<String, Integer> before, Map<String, Integer> after) {
        long both = before.keySet().stream().filter(after::containsKey).count();
        long muchSlower = before.entrySet().stream()
                .filter(entry -> after.containsKey(entry.getKey())
                        && after.get(entry.getKey()) - entry.getValue() > MUCH_SLOWER_MINUTES)
                .count();
        return new StartChange(name, before.size(), after.size(), both == 0 ? 0 : (double) muchSlower / both);
    }

    private static void checkStart(StartChange start, List<String> problems) {
        if (start.reachedAfter() < MIN_REACH_SHARE * start.reachedBefore()) {
            problems.add("from " + start.name() + " only " + start.reachedAfter() + " stations are reached, before "
                    + start.reachedBefore());
        }
        if (start.muchSlowerShare() > MAX_MUCH_SLOWER_SHARE) {
            problems.add("from " + start.name() + " " + Math.round(start.muchSlowerShare() * PERCENT)
                    + "% of the stations take over an hour longer");
        }
    }
}
