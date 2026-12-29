package com.railradius.service;

import com.railradius.dto.TrainOutlook;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Decides whether a new version of a feed may replace the one in use: it must not be worse to ride than keeping the
 * old one. The limits were set on half of the real updates and planted faults of December 2026 and tested on the other
 * half (docs/HOSTING.md, Data refresh).
 */
@Component
class FeedGate {

    // Healthy updates kept at least 0.85 of the trains, one that ends next week keeps 0.25
    private static final double MIN_TRAINS_SHARE = 0.8;
    private static final double MIN_DEPARTURES_SHARE = 0.7;
    private static final double MAX_LOST_STATIONS_SHARE = 0.05;
    // A small feed may close a few halts
    private static final int MAX_LOST_STATIONS = 5;
    private static final double MAX_MOVED_STATIONS_SHARE = 0.2;
    // A wrong clock finds more departures an hour off than at their time; real updates found at least 0.03 fewer
    private static final double MIN_SHIFT_GAIN = 0.02;
    private static final double MIN_SHIFTED_SHARE = 0.03;
    // A new timetable moves some trains by an hour by chance, a wrong clock nearly all that changed
    private static final double MIN_SHIFTED_SHARE_OF_CHANGED = 0.6;
    private static final double MAX_BROKEN_TRIPS_SHARE = 0.05;
    private static final int MAX_GROWTH_FACTOR = 3;
    private static final double MIN_IDS_KEPT_SHARE = 0.9;
    private static final double MIN_SAME_TIMES_SHARE = 0.5;
    private static final int NAMES_SHOWN = 5;
    private static final int PERCENT = 100;

    private final ThinningCheck thinningCheck;
    private final CountryLocator countries;

    FeedGate(ThinningCheck thinningCheck, CountryLocator countries) {
        this.thinningCheck = thinningCheck;
        this.countries = countries;
    }

    /**
     * @param problem    why the new version may not be used; null if it may
     * @param notes      what the owner should know about a version that is used
     * @param comparison null if there is no usable version to compare with
     */
    record Verdict(String problem, List<String> notes, FeedComparison comparison) {}

    /** {@code current} is empty if there is no version in use or it can't be read. */
    Verdict judge(FeedProfile download, Optional<FeedProfile> current, LocalDate today) {
        FeedValidity validity = download.timespan().validity();
        if (validity.lastDay().isBefore(today)) return refused("The download expired on " + validity.lastDay());
        if (validity.firstDay().isAfter(today)) return refused("The download starts on " + validity.firstDay());
        if (download.stations().isEmpty()) return refused("No train of the download runs in the next 4 weeks");
        if (current.isEmpty()) return new Verdict(null, List.of("first version of this feed"), null);
        FeedComparison comparison = FeedComparison.of(current.get(), download, today, countries);
        return new Verdict(problem(comparison, download.timespan(), current.get().timespan(), today).orElse(null),
                notes(comparison), comparison);
    }

    /** For a download that can't be used at all. */
    static Verdict refused(String problem) {
        return new Verdict(problem, List.of(), null);
    }

    private Optional<String> problem(FeedComparison comparison, FeedTimespan download, FeedTimespan current,
                                     LocalDate today) {
        if (comparison.brokenTripsShare() > MAX_BROKEN_TRIPS_SHARE) {
            return Optional.of(percent(comparison.brokenTripsShare()) + "% of the download's trains lost their stops "
                    + "or their days");
        }
        // Even a few trains are better than those of a zip that has none left, but not at wrong places or times
        Optional<String> change = comparison.trainDaysBefore() == 0 ? Optional.empty()
                : change(comparison, download, current, today);
        return change.or(() -> error(comparison));
    }

    private Optional<String> change(FeedComparison comparison, FeedTimespan download, FeedTimespan current,
                                  LocalDate today) {
        TrainOutlook now = thinningCheck.outlook(current, today);
        TrainOutlook ahead = thinningCheck.outlook(download, today);
        double trainsShare = (double) comparison.trainDaysAfter() / comparison.trainDaysBefore();
        if (trainsShare < MIN_TRAINS_SHARE) {
            return Optional.of("The download has only " + comparison.trainsPerDayAfter() + " trains a day in the next "
                    + "4 weeks, the current zip " + comparison.trainsPerDayBefore());
        }
        if (thinningCheck.isThinnedOutThroughout(download, current, today)) {
            return Optional.of("The download has only " + ahead.getNextWeeks()
                    + " trains a day in the next weeks, the current zip's busiest week has " + now.getBusiestWeek());
        }
        int busiestWeek = now.getBusiestWeek();
        int busiestAhead = Collections.max(ahead.getNextWeeks());
        if (busiestWeek > 0 && busiestAhead > MAX_GROWTH_FACTOR * busiestWeek) {
            return Optional.of("The download has " + busiestAhead + " trains a day, the current zip's busiest week "
                    + busiestWeek);
        }
        int lost = comparison.lostStations().size();
        if (lost > Math.max(MAX_LOST_STATIONS, MAX_LOST_STATIONS_SHARE * comparison.stationsBefore())) {
            return Optional.of("The download no longer serves " + lost + " of " + comparison.stationsBefore()
                    + " stations: " + shown(comparison.lostStations()));
        }
        // Against the trains, so fewer trains don't count twice; more trains with the same stops are no loss
        if (comparison.departuresShare() < MIN_DEPARTURES_SHARE * Math.min(1, trainsShare)) {
            return Optional.of("The download's trains lost stops: it has " + percent(comparison.departuresShare())
                    + "% of the departures");
        }
        return Optional.empty();
    }

    private static Optional<String> error(FeedComparison comparison) {
        if (comparison.movedStations() > MAX_MOVED_STATIONS_SHARE * comparison.stationsBefore()) {
            return Optional.of("The download has " + comparison.movedStations() + " of " + comparison.stationsBefore()
                    + " stations over 500 m from where they were");
        }
        if (comparison.shiftOfAll().share() > comparison.sameTimesShare() + MIN_SHIFT_GAIN) {
            return Optional.of(moved(comparison.shiftOfAll(), comparison));
        }
        double changedShare = 1 - comparison.sameTimesShare();
        if (comparison.shiftOfChanged().share()
                > Math.max(MIN_SHIFTED_SHARE, MIN_SHIFTED_SHARE_OF_CHANGED * changedShare)) {
            return Optional.of(moved(comparison.shiftOfChanged(), comparison));
        }
        return Optional.empty();
    }

    private static String moved(FeedComparison.Shift shift, FeedComparison comparison) {
        return String.format(Locale.ROOT, "%d%% of the departures look moved by %+d min, %d%% have the same time",
                percent(shift.share()), shift.minutes(), percent(comparison.sameTimesShare()));
    }

    private static List<String> notes(FeedComparison comparison) {
        List<String> notes = new ArrayList<>();
        if (!comparison.lostStations().isEmpty()) notes.add("no longer serves " + shown(comparison.lostStations()));
        if (comparison.idsKeptShare() < MIN_IDS_KEPT_SHARE) {
            notes.add("stop IDs changed: " + percent(comparison.idsKeptShare()) + "% kept");
        }
        if (comparison.sameTimesShare() < MIN_SAME_TIMES_SHARE) {
            notes.add("new times: " + percent(comparison.sameTimesShare()) + "% of the departures as before");
        }
        return notes;
    }

    static String shown(List<String> names) {
        String text = String.join(", ", names.subList(0, Math.min(NAMES_SHOWN, names.size())));
        return names.size() <= NAMES_SHOWN ? text : text + " and " + (names.size() - NAMES_SHOWN) + " more";
    }

    private static int percent(double share) {
        return (int) Math.round(share * PERCENT);
    }
}
