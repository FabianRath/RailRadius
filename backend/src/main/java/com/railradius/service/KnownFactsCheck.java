package com.railradius.service;

import com.railradius.dto.TrainOutlook;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Tests a store file against the real railway ({@link KnownFacts}), what no comparison with the last store can do: a
 * fault that was always there looks the same in both. A fact has to hold in one of the next 4 weeks; when it holds
 * now and no longer in the last one, the feed runs out and the fact only warns.
 * <p>
 * With the store that is served today as second file, only facts that this one broke fail the check: so faults known
 * for long don't stop a refresh, and no list of them has to be kept.
 */
final class KnownFactsCheck {

    // A middling day: more than half of the week, so holidays don't count against a daily train
    private static final int MOST_DAYS = 4;
    private static final double ONE_STATION_METERS = 200;
    // Beyond its limit by less than this, a fact is off: the real timetable may have changed that much
    private static final double OFF_SHARE = 0.25;
    private static final double THIN_SHARE = 0.6;
    // Next to a border a station of the neighbour may count as the country's
    private static final double BORDER_SHARE = 0.05;

    enum Status { OK, PAUSED, RUNS_OUT, OFF, FAILED }

    enum Cause {
        NO_TRAINS("Station without trains: feed expired, thinned out, or lacks the operator"),
        NO_STATION("Station not on the map"),
        CUT("Direct train cut in parts: the feeds end it and start it again under its number"),
        CHANGE("No direct train, though trains meet end to start: cut without a number, or at the border"),
        NOT_DIRECT("No direct train in the data"),
        TOO_FEW("Too few trains"),
        TIME("Wrong travel time"),
        CLOCK("No direct train at that time of day, though at others: feed an hour off, or a new timetable"),
        ZONE("Stations in the wrong time zone"),
        SPLIT("One station shown as several"),
        MERGED("Two stations shown as one"),
        GHOST("Shown as a station, but nobody can get on or off"),
        COUNT("Number of stations or trains far from the real one"),
        RUNS_OUT("Holds now, but not in the last of the 4 weeks: refresh the feed");

        private final String title;

        Cause(String title) {
            this.title = title;
        }
    }

    // In the order the report lists them
    private enum Mark {
        NEW("NEW "), FAIL("FAIL"), WARN("warn");

        private final String shown;

        Mark(String shown) {
            this.shown = shown;
        }
    }

    /** A line of the facts file as the report shows it. */
    private record Line(Mark mark, String text) {}

    record Finding(KnownFacts.Fact fact, Status status, Cause cause, String detail) {
        static Finding ok(KnownFacts.Fact fact) {
            return new Finding(fact, Status.OK, null, "");
        }
    }

    private final StoreFacts store;
    private final LocalDate today;

    KnownFactsCheck(BinaryCacheStore.BinaryCacheData data, LocalDate today) {
        this.store = new StoreFacts(data, today);
        this.today = today;
    }

    /** Arguments: the facts file, the store file, then optionally the served store file and today (yyyy-mm-dd). */
    public static void main(String[] args) {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: KnownFactsCheck <facts> <store> [<served store>] [<today>]");
        }
        List<String> rest = new ArrayList<>(Arrays.asList(args).subList(2, args.length));
        LocalDate today = !rest.isEmpty() && rest.getLast().matches("\\d{4}-\\d{2}-\\d{2}")
                ? LocalDate.parse(rest.removeLast()) : LocalDate.now();
        KnownFacts facts = KnownFacts.read(Path.of(args[0]));
        Checked now = checked(facts, args[1], today)
                .orElseThrow(() -> new IllegalArgumentException("Not a usable store file: " + args[1]));
        Optional<Checked> served = rest.isEmpty() ? Optional.empty() : checked(facts, rest.getFirst(), today);
        boolean broken = report(now.findings(), served.map(Checked::findings).orElse(List.of()));
        served.ifPresent(before -> StationChanges.between(before.stations(), now.stations()).report()
                .forEach(System.out::println));
        if (served.isEmpty() && !rest.isEmpty()) {
            System.out.println("\nNOT COMPARED: " + rest.getFirst() + " is no store file of this build's format. "
                    + "Every failed fact counts, and no station change is shown.");
        }
        System.exit(broken ? 1 : 0);
    }

    /** What is kept of a store, so that only one is in memory at a time. */
    private record Checked(List<Finding> findings, StationTrains stations) {}

    private static Optional<Checked> checked(KnownFacts facts, String storeFile, LocalDate today) {
        return new BinaryCacheStore(storeFile).load().map(data -> {
            KnownFactsCheck check = new KnownFactsCheck(data, today);
            return new Checked(facts.facts().stream().map(check::check).toList(), check.store.stationTrains());
        });
    }

    /** Prints the findings by cause, new ones first, and says whether they should stop a deploy. */
    private static boolean report(List<Finding> findings, List<Finding> served) {
        boolean compared = !served.isEmpty();
        // Per cause the lines of the facts file, each with what was found in one or both directions
        Map<Cause, Map<Line, Set<String>>> groups = new EnumMap<>(Cause.class);
        int broken = 0;
        int repaired = 0;
        for (int i = 0; i < findings.size(); i++) {
            Finding finding = findings.get(i);
            boolean failed = finding.status() == Status.FAILED;
            boolean failedBefore = compared && served.get(i).status() == Status.FAILED;
            if (failed && !failedBefore) broken++;
            if (failedBefore && !failed) repaired++;
            if (finding.cause() == null) continue;
            Mark mark = !failed ? Mark.WARN : compared && !failedBefore ? Mark.NEW : Mark.FAIL;
            groups.computeIfAbsent(finding.cause(), cause -> new TreeMap<>(
                            Comparator.comparing(Line::mark).thenComparing(Line::text)))
                    .computeIfAbsent(new Line(mark, finding.fact().text()), line -> new LinkedHashSet<>())
                    .add("            " + finding.detail());
        }
        groups.forEach((cause, lines) -> {
            System.out.println("\n" + cause.title + " (" + lines.size() + ")");
            lines.forEach((line, details) -> System.out.println("  " + line.mark().shown + "  " + line.text() + "\n"
                    + String.join("\n", details)));
        });
        System.out.println("\n" + findings.size() + " facts: " + Arrays.stream(Status.values())
                .map(status -> findings.stream().filter(finding -> finding.status() == status).count() + " " + status)
                .toList());
        if (compared) {
            System.out.println("Against the served store: " + broken + " newly failed, " + repaired + " repaired");
        }
        return broken > 0;
    }

    Finding check(KnownFacts.Fact fact) {
        if (fact.pausedUntil() != null && !today.isAfter(fact.pausedUntil())) {
            return new Finding(fact, Status.PAUSED, null, "");
        }
        return switch (fact.claim()) {
            case KnownFacts.DirectTrain train -> directTrain(fact, train);
            case KnownFacts.OneStation one -> oneStation(fact, one.place());
            case KnownFacts.TwoStations two -> twoStations(fact, two);
            case KnownFacts.NoStation ghost -> store.stationsNamed(ghost.name()).isEmpty() ? Finding.ok(fact)
                    : new Finding(fact, Status.FAILED, Cause.GHOST, "trains stop there on the map");
            case KnownFacts.DirectStations direct -> range(fact,
                    new int[] {store.directStationCount(store.stationsAt(direct.place()))}, direct.min(), direct.max());
            case KnownFacts.CountryStations stations ->
                    range(fact, store.stationsPerWeek(stations.country()), stations.min(), stations.max());
            case KnownFacts.CountryClock clock -> {
                List<Integer> off = store.stationsOffClock(clock.country(), clock.zone());
                int stations = Arrays.stream(store.stationsPerWeek(clock.country())).max().orElse(0);
                yield off.size() <= stations * BORDER_SHARE ? Finding.ok(fact)
                        : new Finding(fact, Status.FAILED, Cause.ZONE, off.size() + " of " + stations
                                + " stations, such as " + store.name(off.getFirst()));
            }
            case KnownFacts.CountryTrains trains -> range(fact, weeklyMedians(store.trainsPerDay(trains.country())),
                    trains.minPerDay(), Integer.MAX_VALUE);
        };
    }

    private Finding directTrain(KnownFacts.Fact fact, KnownFacts.DirectTrain train) {
        List<Integer> from = store.stationsAt(train.from());
        List<Integer> to = store.stationsAt(train.to());
        for (KnownFacts.Place place : List.of(train.from(), train.to())) {
            List<Integer> stations = store.stationsAt(place);
            if (stations.isEmpty()) return new Finding(fact, Status.FAILED, Cause.NO_STATION, place.name());
            if (stations.stream().noneMatch(store::hasTrains)) {
                return new Finding(fact, Status.FAILED, Cause.NO_TRAINS, place.name() + feedState(stations));
            }
        }
        StoreFacts.DirectTrains direct = store.directTrains(from, to, train.leaves(), train.arrives());
        Status status = byWeek(week -> daysWith(direct.perDay(), week, train.minPerDay()) >= daysNeeded(train));
        String shown = shown(train, direct);
        if (direct.any() && status != Status.FAILED) {
            boolean slow = train.limitsTime() && direct.fastestMinutes() > train.maxMinutes();
            if (slow || direct.fastestMinutes() < train.minMinutes()) {
                boolean off = slow && direct.fastestMinutes() <= train.maxMinutes() * (1 + OFF_SHARE);
                return new Finding(fact, off ? Status.OFF : Status.FAILED, Cause.TIME, shown);
            }
            return status == Status.OK ? Finding.ok(fact)
                    : new Finding(fact, status, Cause.RUNS_OUT, shown + feedState(both(from, to)));
        }
        return withoutEnoughTrains(fact, train, from, to, direct);
    }

    private Finding withoutEnoughTrains(KnownFacts.Fact fact, KnownFacts.DirectTrain train, List<Integer> from,
                                        List<Integer> to, StoreFacts.DirectTrains direct) {
        String way = way(train);
        String shown = shown(train, direct);
        if (!direct.any()) {
            StoreFacts.DirectTrains others =
                    store.directTrains(from, to, KnownFacts.ClockWindow.ALL_DAY, KnownFacts.ClockWindow.ALL_DAY);
            if (others.any()) {
                return new Finding(fact, Status.FAILED, Cause.CLOCK, way + "at other times " + perDay(others.perDay()));
            }
        }
        Optional<StoreFacts.CutTrain> cut = store.cutTrain(from, to,
                train.limitsTime() ? train.maxMinutes() * (1 + OFF_SHARE) : Double.POSITIVE_INFINITY);
        if (cut.isPresent() && (cut.get().number() != null || !direct.any())) {
            String parts = "in parts at " + String.join(", ", cut.get().cutAt()) + ", " + time(cut.get().minutes())
                    + (cut.get().number() == null ? "" : ", train " + cut.get().number());
            return new Finding(fact, Status.FAILED, cut.get().number() == null ? Cause.CHANGE : Cause.CUT,
                    direct.any() ? shown + "; more " + parts : way + parts);
        }
        if (!direct.any()) {
            return new Finding(fact, Status.FAILED, Cause.NOT_DIRECT, shown + feedState(both(from, to)));
        }
        int enough = (int) Math.ceil(train.minPerDay() * (1 - OFF_SHARE));
        boolean off = byWeek(week -> daysWith(direct.perDay(), week, enough) >= daysNeeded(train)) != Status.FAILED;
        return new Finding(fact, off ? Status.OFF : Status.FAILED, Cause.TOO_FEW, shown + feedState(both(from, to)));
    }

    private static String way(KnownFacts.DirectTrain train) {
        return train.from().name() + " > " + train.to().name() + ": ";
    }

    private static String shown(KnownFacts.DirectTrain train, StoreFacts.DirectTrains direct) {
        if (!direct.any()) return way(train) + "none";
        return way(train) + perDay(direct.perDay()) + ", fastest " + time(direct.fastestMinutes());
    }

    private static int daysNeeded(KnownFacts.DirectTrain train) {
        return Math.min(train.minDaysPerWeek(), MOST_DAYS);
    }

    private Finding oneStation(KnownFacts.Fact fact, KnownFacts.Place place) {
        List<Integer> stations = store.stationsAt(place, ONE_STATION_METERS).stream().filter(store::hasTrains).toList();
        if (stations.isEmpty()) return new Finding(fact, Status.FAILED, Cause.NO_STATION, place.name());
        return stations.size() == 1 ? Finding.ok(fact)
                : new Finding(fact, Status.FAILED, Cause.SPLIT, String.join(" / ", names(stations)));
    }

    private Finding twoStations(KnownFacts.Fact fact, KnownFacts.TwoStations two) {
        List<Integer> first = store.stationsAt(two.first()).stream().filter(store::hasTrains).limit(1).toList();
        List<Integer> second = store.stationsAt(two.second()).stream().filter(store::hasTrains).limit(1).toList();
        if (!first.isEmpty() && !second.isEmpty() && !first.equals(second)) return Finding.ok(fact);
        if (first.isEmpty() && second.isEmpty()) {
            return new Finding(fact, Status.FAILED, Cause.NO_TRAINS, two.first().name() + " / " + two.second().name());
        }
        return new Finding(fact, Status.FAILED, Cause.MERGED,
                "only " + String.join(" / ", names(both(first, second))));
    }

    /** {@code perWeek} has one value a week, or one for all of them. */
    private Finding range(KnownFacts.Fact fact, int[] perWeek, int min, int max) {
        Status status = byWeek(week -> perWeek[week % perWeek.length] >= min && perWeek[week % perWeek.length] <= max);
        if (status == Status.OK) return Finding.ok(fact);
        String shown = perWeek.length == 1 ? "shows " + perWeek[0] : "week by week " + Arrays.toString(perWeek);
        if (status == Status.RUNS_OUT) return new Finding(fact, status, Cause.RUNS_OUT, shown);
        boolean off = Arrays.stream(perWeek)
                .anyMatch(value -> value >= min * (1 - OFF_SHARE) && value <= max * (1 + OFF_SHARE));
        return new Finding(fact, off ? Status.OFF : Status.FAILED, Cause.COUNT, shown);
    }

    /** OK if it holds in the last week, else RUNS_OUT if in an earlier one: the first weeks may be holidays. */
    private static Status byWeek(IntPredicate holds) {
        if (holds.test(StoreFacts.WEEKS - 1)) return Status.OK;
        return IntStream.range(0, StoreFacts.WEEKS).anyMatch(holds) ? Status.RUNS_OUT : Status.FAILED;
    }

    private static int daysWith(int[] perDay, int week, int count) {
        return (int) Arrays.stream(perDay, week * StoreFacts.DAYS_PER_WEEK, (week + 1) * StoreFacts.DAYS_PER_WEEK)
                .filter(trains -> trains >= count).count();
    }

    private static String perDay(int[] perDay) {
        return "a day in weeks 1 to 4 " + Arrays.toString(weeklyMedians(perDay)) + " on "
                + Arrays.stream(perDay).filter(trains -> trains > 0).count() + " of " + StoreFacts.DAYS + " days";
    }

    private static int[] weeklyMedians(int[] perDay) {
        return IntStream.range(0, StoreFacts.WEEKS).map(week -> StoreFacts.medianOfWeek(perDay, week)).toArray();
    }

    /** The feeds the stations' IDs come from that run fewer trains than they used to; empty if none does. */
    private String feedState(Collection<Integer> stations) {
        return stations.stream().map(store::feedOf).flatMap(Optional::stream).distinct().map(feed -> {
            TrainOutlook outlook = ThinningCheck.outlook(feed, today);
            boolean thin = outlook.getNextWeeks().stream()
                    .anyMatch(week -> week < THIN_SHARE * outlook.getBusiestWeek());
            return thin ? "; feed " + feed.source() + " ends " + feed.trainsEnd() + ", trains a day "
                    + outlook.getNextWeeks() + ", once " + outlook.getBusiestWeek() : "";
        }).collect(Collectors.joining());
    }

    private static List<Integer> both(List<Integer> first, List<Integer> second) {
        return Stream.concat(first.stream(), second.stream()).distinct().toList();
    }

    private List<String> names(List<Integer> stations) {
        return stations.stream().map(store::name).toList();
    }

    private static String time(int minutes) {
        return String.format("%d:%02d", minutes / 60, minutes % 60);
    }
}
