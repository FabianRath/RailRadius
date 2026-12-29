package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What became of the served store's stations in a new one: one that is two now, two that are one, and near and alike
 * entries side by side. A load can merge stations differently because a feed renamed or moved a stop, which no other
 * check notices. Judges nothing: whoever builds the data reads the busiest changes ({@link KnownFactsCheck} prints
 * them).
 *
 * @param split   stations of the new store that were one, first those of two feeds
 * @param joined  stations of the served store that are one now
 * @param alike   stations of the new store that may be one, those first that did not stand side by side before
 * @param renamed how many stations have another ID now: links to them no longer work
 * @param added   how many have trains now and no counterpart before
 * @param gone    how many had trains and have no counterpart now
 */
record StationChanges(List<Change> split, List<Change> joined, List<Change> alike, int renamed, int added, int gone) {

    private static final int MAX_LINES = 11;
    // The timetables of two loads differ; a platform or a feed's copy still keeps most of its trains
    private static final double MIN_SAME_TRAINS = 0.5;
    // A main station and its underground platforms lie up to 280 m apart
    private static final double NEAR_METERS = 400;
    private static final Comparator<Change> BUSIEST_FIRST = Comparator.comparingDouble(Change::otherTrainsPerDay)
            .reversed().thenComparing(change -> change.other().getId());

    /** Two places, the busier one first, and whether the pair is new. */
    record Change(Station station, double trainsPerDay, Station other, double otherTrainsPerDay, boolean isNew) {

        private boolean ofOneFeed() {
            return StopIds.source(station.getId()).equals(StopIds.source(other.getId()));
        }

        private String line() {
            return String.format(Locale.ROOT, "  %s%6.1f a day  %s (%s) | %s (%s), %.0f a day, %.0f m", isNew ? "" : "old ",
                    otherTrainsPerDay, other.getName(), other.getId(), station.getName(), station.getId(), trainsPerDay,
                    StationTrains.meters(station, other));
        }
    }

    static StationChanges between(StationTrains served, StationTrains now) {
        List<Integer> gone = onlyIn(served, now);
        List<Integer> added = onlyIn(now, served);
        Map<Integer, Integer> successors = served.sameTrainsIn(now, gone, MIN_SAME_TRAINS);
        Map<Integer, Integer> predecessors = now.sameTrainsIn(served, added, MIN_SAME_TRAINS);
        List<Change> split = new ArrayList<>();
        Set<Integer> renamed = new HashSet<>();
        predecessors.forEach((station, before) -> {
            Integer rest = after(before, served, now, successors);
            if (station.equals(rest)) {
                renamed.add(station);
            } else if (rest != null) {
                split.add(change(now, station, rest, true));
            }
        });
        List<Change> joined = new ArrayList<>();
        successors.forEach((station, after) -> {
            Integer first = after(after, now, served, predecessors);
            if (first != null && !station.equals(first)) joined.add(change(served, station, first, true));
        });
        // One feed's two entries are mostly two stations, as the feed itself says; two feeds' are mostly one
        split.sort(Comparator.comparing(Change::ofOneFeed).thenComparing(BUSIEST_FIRST));
        joined.sort(BUSIEST_FIRST);
        return new StationChanges(split, joined, alike(served, now), renamed.size(),
                added.size() - predecessors.size(), gone.size() - successors.size());
    }

    /** What the station of one store is in the other: the one with its ID, else the one with its trains, or null. */
    private static Integer after(int station, StationTrains from, StationTrains to, Map<Integer, Integer> bySameTrains) {
        String id = from.station(station).getId();
        return to.ids().contains(id) ? Integer.valueOf(to.index(id)) : bySameTrains.get(station);
    }

    private static List<Integer> onlyIn(StationTrains store, StationTrains other) {
        return store.ids().stream().filter(id -> !other.ids().contains(id)).map(store::index).toList();
    }

    private static List<Change> alike(StationTrains served, StationTrains now) {
        Set<Set<String>> before = served.nearAndAlike(NEAR_METERS).stream().map(pair -> ids(served, pair))
                .collect(Collectors.toSet());
        return now.nearAndAlike(NEAR_METERS).stream()
                .map(pair -> change(now, pair.station(), pair.other(), !before.contains(ids(now, pair))))
                .sorted(Comparator.comparing(Change::isNew).reversed().thenComparing(BUSIEST_FIRST)).toList();
    }

    private static Set<String> ids(StationTrains store, StationTrains.Pair pair) {
        return Set.of(store.station(pair.station()).getId(), store.station(pair.other()).getId());
    }

    private static Change change(StationTrains store, int station, int other, boolean isNew) {
        double trains = store.trainsPerDay(station);
        double otherTrains = store.trainsPerDay(other);
        return trains >= otherTrains
                ? new Change(store.station(station), trains, store.station(other), otherTrains, isNew)
                : new Change(store.station(other), otherTrains, store.station(station), trains, isNew);
    }

    /** At most about 40 lines. */
    List<String> report() {
        List<String> lines = new ArrayList<>();
        add(lines, "One station before, two now", split);
        add(lines, "Two stations before, one now", joined);
        add(lines, "Side by side with a like name (old: before too)", alike);
        lines.add("");
        lines.add("Places: " + renamed + " with another ID, " + added + " new, " + gone + " gone");
        return lines;
    }

    private static void add(List<String> lines, String title, List<Change> changes) {
        lines.add("");
        lines.add(title + " (" + changes.size() + ")");
        changes.stream().limit(MAX_LINES).map(Change::line).forEach(lines::add);
    }
}
