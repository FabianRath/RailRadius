package com.railradius.service;

import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.util.FeedFiles;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a data refresh did, as text the owner reads in two minutes: first whether anything is to be done, then the
 * feeds, then the network. Names feeds, never where they are downloaded from.
 */
final class RefreshReport {

    private static final int LINES_SHOWN = 12;
    private static final int PERCENT = 100;

    private final LocalDate today;
    // What the reader starts the refresh's commands with
    private final String command;
    private final RefreshState state;
    private final List<String> zipSources;
    private final Collection<FeedSource> registered;
    // Null at the first run, without a served store
    private final StoreComparison comparison;
    private final List<String> newFlags;
    private final List<String> unusedOverrides;
    private final List<String> leftOutTrips;
    private final StringBuilder text = new StringBuilder();

    RefreshReport(LocalDate today, String command, RefreshState state, List<String> zipSources,
                  Collection<FeedSource> registered, StoreComparison comparison, List<String> newFlags,
                  List<String> unusedOverrides, List<String> leftOutTrips) {
        this.today = today;
        this.command = command;
        this.state = state;
        this.zipSources = zipSources;
        this.registered = registered;
        this.comparison = comparison;
        this.newFlags = newFlags;
        this.unusedOverrides = unusedOverrides;
        this.leftOutTrips = leftOutTrips;
    }

    boolean isHeld() {
        return comparison != null && !comparison.problems().isEmpty();
    }

    /** Of a run without a new store, as no feed has changed. */
    String nothingNew() {
        return text("nothing new");
    }

    String text() {
        return text(isHeld() ? "HELD, needs a look" : "ready");
    }

    private String text(String outcome) {
        text.setLength(0);
        line("RailRadius data refresh, " + today + ": " + outcome);
        if (isHeld()) {
            section("Why the new store was not released", comparison.problems(), comparison.problems().size());
            line("Release it anyway: " + command + " release");
            line("Or take a feed's last version back and build again: " + command + " back <feed>");
        }
        feeds();
        if (comparison != null) network();
        section("Trips left out, as the search can't take them", leftOutTrips, LINES_SHOWN);
        section("New flags of the station check (an override fixes a wrong stop)", newFlags, LINES_SHOWN);
        section("Station overrides that match no stop any more", unusedOverrides, LINES_SHOWN);
        return text.toString();
    }

    private void feeds() {
        List<String> refused = new ArrayList<>();
        List<String> notDownloaded = new ArrayList<>();
        List<RefreshState.Change> changes = new ArrayList<>();
        state.feeds().forEach((source, feed) -> {
            changes.addAll(feed.changes());
            if (feed.problem() == null) return;
            String days = " (for " + ChronoUnit.DAYS.between(feed.problemSince(), today) + " days)";
            (feed.held() ? refused : notDownloaded).add(source + ": " + feed.problem() + days);
        });
        section("Refused, the zip from before stays in use (take it anyway: " + command + " accept <feed>)",
                refused, refused.size());
        section("Not downloaded", notDownloaded, notDownloaded.size());
        // The biggest losses first: the gate lets a small one pass
        section("New versions in use", changes.stream()
                .sorted(Comparator.comparingDouble(RefreshReport::loss).reversed())
                .map(RefreshReport::changeText).toList(), 2 * LINES_SHOWN);
        List<String> onHold = registered.stream().sorted(Comparator.comparing(FeedSource::source))
                .flatMap(feed -> feed.holdOn(today).stream()
                        .map(hold -> feed.source() + " until " + hold.until() + ": " + hold.reason())).toList();
        section("On hold in the feed list", onHold, onHold.size());
        Set<String> downloadable = registered.stream().map(FeedSource::source).collect(Collectors.toSet());
        section("Without a download URL, refreshed by hand", zipSources.stream()
                .filter(source -> !downloadable.contains(FeedFiles.feed(source))).toList(),
                LINES_SHOWN);
    }

    private static double loss(RefreshState.Change change) {
        FeedComparison comparison = change.comparison();
        if (comparison == null) return 0;
        double trains = 1 - (double) comparison.trainDaysAfter() / Math.max(1, comparison.trainDaysBefore());
        return Math.max(trains, (double) comparison.lostStations().size() / Math.max(1, comparison.stationsBefore()));
    }

    private static String changeText(RefreshState.Change change) {
        FeedComparison comparison = change.comparison();
        String numbers = comparison == null ? "" : String.format("trains a day %d -> %d, stations %d -> %d",
                comparison.trainsPerDayBefore(), comparison.trainsPerDayAfter(), comparison.stationsBefore(),
                comparison.stationsAfter());
        List<String> parts = new ArrayList<>(change.notes());
        if (!numbers.isEmpty()) parts.addFirst(numbers);
        if (change.forced()) parts.addFirst("accepted by hand");
        return change.source() + ": " + String.join("; ", parts);
    }

    private void network() {
        section("Stations gone, busiest first", comparison.lostStations().stream().map(RefreshReport::station).toList(),
                LINES_SHOWN);
        section("New stations, busiest first", comparison.gainedStations().stream().map(RefreshReport::station)
                .toList(), LINES_SHOWN);
        section("One station became several", comparison.splits(), LINES_SHOWN);
        section("Several stations became one", comparison.fusions(), LINES_SHOWN);
        section("Trains a day in the store", comparison.feedChanges().stream()
                .filter(change -> change.trainsBefore() != change.trainsAfter())
                .sorted(Comparator.comparingInt(change -> change.trainsAfter() - change.trainsBefore()))
                .map(change -> change.source() + ": " + change.trainsBefore() + " -> " + change.trainsAfter())
                .toList(), LINES_SHOWN);
        section("Stations reached with 2 changes", comparison.starts().stream().map(start -> String.format(
                "%s: %d -> %d, %d%% over an hour slower", start.name(), start.reachedBefore(), start.reachedAfter(),
                Math.round(start.muchSlowerShare() * PERCENT))).toList(), comparison.starts().size());
        section("Journeys that got slower", comparison.slower().stream().map(StoreComparison.JourneyChange::text)
                .toList(), LINES_SHOWN);
        section("Journeys that got faster", comparison.faster().stream().map(StoreComparison.JourneyChange::text)
                .toList(), LINES_SHOWN);
    }

    private static String station(ServedPlace station) {
        return station.name() + " (" + station.id() + ")";
    }

    /** Left out if it has no lines. */
    private void section(String title, Collection<String> lines, int shown) {
        if (lines.isEmpty()) return;
        line("");
        line(title + ": " + lines.size());
        lines.stream().limit(shown).forEach(item -> line("  " + item));
        if (lines.size() > shown) line("  and " + (lines.size() - shown) + " more");
    }

    private void line(String content) {
        text.append(content).append('\n');
    }
}
