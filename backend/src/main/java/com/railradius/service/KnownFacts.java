package com.railradius.service;

import com.railradius.util.GtfsTime;
import com.railradius.util.ResourceLines;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Facts about the real railway that hold for years, read from {@code docs/known-trains.txt}, whose head describes the
 * format. {@link KnownFactsCheck} tests a store file against them.
 *
 * @param places the stations the facts name, with their real position: a feed's own IDs, names and merges can't hide
 *               a fault from a check that looks for them on the ground
 */
record KnownFacts(Map<String, Place> places, List<Fact> facts) {

    private static final int NO_MINUTES = -1;
    // Feeds put a large station up to a few hundred metres from its middle
    private static final double PLACE_RADIUS_METERS = 400;
    private static final String PLACES = "places";
    private static final String TRAINS = "trains";
    private static final String STATIONS = "stations";
    private static final String COUNTRIES = "countries";
    private static final String SOURCE_SEPARATOR = "\\s+\\|\\s+";
    private static final String CONDITION_SEPARATOR = "\\s*,\\s*";
    private static final Pattern PLACE = Pattern.compile("(.+?) = (-?[\\d.]+) (-?[\\d.]+)(?: within (\\d+) m)?");
    // "Zürich HB - München Hbf: ..." both ways, "Zürich HB > München Hbf: ..." one way
    private static final Pattern FACT = Pattern.compile("(.+?)(?: ([->]) (.+?))?: (.+)");
    private static final Pattern PAUSED = Pattern.compile("paused until (\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern MAX_TIME = Pattern.compile("at most (\\d+:\\d{2})");
    private static final Pattern MIN_TIME = Pattern.compile("at least (\\d+:\\d{2})");
    private static final Pattern PER_DAY = Pattern.compile("at least (\\d+) a day");
    private static final Pattern PER_WEEK = Pattern.compile("on (\\d) days a week");
    private static final Pattern LEAVES = Pattern.compile("leaves (\\d+:\\d{2}) to (\\d+:\\d{2})");
    private static final Pattern ARRIVES = Pattern.compile("arrives (\\d+:\\d{2}) to (\\d+:\\d{2})");
    private static final Pattern DIRECT_STATIONS = Pattern.compile("(\\d+) to (\\d+) direct stations");
    private static final Pattern CLOCK = Pattern.compile("clock (\\S+/\\S+)");
    private static final Pattern STATION_COUNT = Pattern.compile("(\\d+) to (\\d+) stations");

    /** Stations within {@code radiusMeters} count as the place. */
    record Place(String name, double latitude, double longitude, double radiusMeters) {}

    /** One line of the file: its text, where to look it up, and until when it is not checked (null: checked). */
    record Fact(String text, String source, LocalDate pausedUntil, Claim claim) {}

    sealed interface Claim {}

    /** Minutes of the day on a station's clocks, both ends included; from after to spans midnight. */
    record ClockWindow(int fromMinute, int toMinute) {
        static final ClockWindow ALL_DAY = new ClockWindow(0, GtfsTime.MINUTES_PER_DAY - 1);

        boolean contains(int minuteOfDay) {
            return fromMinute <= toMinute ? fromMinute <= minuteOfDay && minuteOfDay <= toMinute
                    : fromMinute <= minuteOfDay || minuteOfDay <= toMinute;
        }
    }

    /**
     * A direct train between two places; {@code minDaysPerWeek} is 7 unless the train runs on fewer days. Only trains
     * that leave and arrive within the windows count.
     */
    record DirectTrain(Place from, Place to, int minMinutes, int maxMinutes, int minPerDay, int minDaysPerWeek,
                       ClockWindow leaves, ClockWindow arrives) implements Claim {
        boolean limitsTime() {
            return maxMinutes != NO_MINUTES;
        }
    }

    /** Trains stop at the place, and the map shows it as one station. */
    record OneStation(Place place) implements Claim {}

    /** Two places that a wrong merge would turn into one. */
    record TwoStations(Place first, Place second) implements Claim {}

    /** A name of a junction, a tunnel or a border that no passenger can get on or off at. */
    record NoStation(String name) implements Claim {}

    record DirectStations(Place place, int min, int max) implements Claim {}

    record CountryStations(String country, int min, int max) implements Claim {}

    record CountryTrains(String country, int minPerDay) implements Claim {}

    /** The country's stations show the time of the zone, but for a few next to a border. */
    record CountryClock(String country, ZoneId zone) implements Claim {}

    static KnownFacts read(Path file) {
        Map<String, Place> places = new LinkedHashMap<>();
        List<Fact> facts = new ArrayList<>();
        for (ResourceLines.HeadedLine line : ResourceLines.readUnderHeadings(file)) {
            try {
                if (PLACES.equals(line.heading())) {
                    Place place = place(line.line());
                    if (places.put(place.name(), place) != null) throw invalid("the place is there twice");
                } else {
                    facts.addAll(facts(line, places));
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(file + ", \"" + line.line() + "\": " + e.getMessage(), e);
            }
        }
        return new KnownFacts(places, facts);
    }

    private static Place place(String line) {
        Matcher matcher = matched(PLACE, line.split(SOURCE_SEPARATOR)[0]);
        double radiusMeters = matcher.group(4) == null ? PLACE_RADIUS_METERS : Double.parseDouble(matcher.group(4));
        return new Place(matcher.group(1), Double.parseDouble(matcher.group(2)), Double.parseDouble(matcher.group(3)),
                radiusMeters);
    }

    /** One fact per condition of the line, except that a train's conditions belong together, and one per direction. */
    private static List<Fact> facts(ResourceLines.HeadedLine headed, Map<String, Place> places) {
        String[] parts = headed.line().split(SOURCE_SEPARATOR, 2);
        Matcher line = matched(FACT, parts[0]);
        List<String> conditions = new ArrayList<>(List.of(line.group(4).split(CONDITION_SEPARATOR)));
        LocalDate pausedUntil = null;
        Matcher paused = PAUSED.matcher(conditions.getLast());
        if (paused.matches()) {
            pausedUntil = LocalDate.parse(paused.group(1));
            conditions.removeLast();
        }
        String source = parts.length > 1 ? parts[1] : "";
        String subject = line.group(1);
        List<Fact> facts = new ArrayList<>();
        switch (headed.heading()) {
            case TRAINS -> {
                Place from = known(subject, places);
                Place to = known(line.group(3), places);
                facts.add(new Fact(parts[0], source, pausedUntil, directTrain(from, to, conditions)));
                if (line.group(2).equals("-")) {
                    facts.add(new Fact(parts[0], source, pausedUntil, directTrain(to, from, conditions)));
                }
            }
            case STATIONS -> {
                for (String condition : conditions) {
                    facts.add(new Fact(parts[0].substring(0, line.start(4)) + condition, source, pausedUntil,
                            stationClaim(subject, line.group(3), condition, places)));
                }
            }
            case COUNTRIES -> {
                for (String condition : conditions) {
                    facts.add(new Fact(subject + ": " + condition, source, pausedUntil,
                            countryClaim(subject.substring(0, 2), condition)));
                }
            }
            case null, default -> throw invalid("unknown heading " + headed.heading());
        }
        return facts;
    }

    private static DirectTrain directTrain(Place from, Place to, List<String> conditions) {
        int minMinutes = 0;
        int maxMinutes = NO_MINUTES;
        int minPerDay = 1;
        int minDaysPerWeek = 7;
        ClockWindow leaves = ClockWindow.ALL_DAY;
        ClockWindow arrives = ClockWindow.ALL_DAY;
        for (String condition : conditions) {
            Matcher matcher;
            if ((matcher = MAX_TIME.matcher(condition)).matches()) maxMinutes = minutes(matcher.group(1));
            else if ((matcher = MIN_TIME.matcher(condition)).matches()) minMinutes = minutes(matcher.group(1));
            else if ((matcher = PER_DAY.matcher(condition)).matches()) minPerDay = Integer.parseInt(matcher.group(1));
            else if ((matcher = PER_WEEK.matcher(condition)).matches()) {
                minDaysPerWeek = Integer.parseInt(matcher.group(1));
            } else if ((matcher = LEAVES.matcher(condition)).matches()) leaves = clockWindow(matcher);
            else if ((matcher = ARRIVES.matcher(condition)).matches()) arrives = clockWindow(matcher);
            else throw invalid("unknown condition \"" + condition + "\"");
        }
        return new DirectTrain(from, to, minMinutes, maxMinutes, minPerDay, minDaysPerWeek, leaves, arrives);
    }

    private static ClockWindow clockWindow(Matcher matcher) {
        return new ClockWindow(minutes(matcher.group(1)), minutes(matcher.group(2)));
    }

    private static Claim stationClaim(String subject, String other, String condition, Map<String, Place> places) {
        if (condition.equals("not a station")) return new NoStation(subject);
        Place place = known(subject, places);
        if (condition.equals("two stations")) return new TwoStations(place, known(other, places));
        if (condition.equals("one station")) return new OneStation(place);
        Matcher range = matched(DIRECT_STATIONS, condition);
        return new DirectStations(place, Integer.parseInt(range.group(1)), Integer.parseInt(range.group(2)));
    }

    private static Claim countryClaim(String country, String condition) {
        Matcher perDay = PER_DAY.matcher(condition.replace("trains ", ""));
        if (perDay.matches()) return new CountryTrains(country, Integer.parseInt(perDay.group(1)));
        Matcher clock = CLOCK.matcher(condition);
        if (clock.matches()) return new CountryClock(country, ZoneId.of(clock.group(1)));
        Matcher range = matched(STATION_COUNT, condition);
        return new CountryStations(country, Integer.parseInt(range.group(1)), Integer.parseInt(range.group(2)));
    }

    private static int minutes(String hoursAndMinutes) {
        return GtfsTime.parseSeconds(hoursAndMinutes) / GtfsTime.SECONDS_PER_MINUTE;
    }

    private static Place known(String name, Map<String, Place> places) {
        Place place = places.get(name);
        if (place == null) throw invalid("no place \"" + name + "\" under ## " + PLACES);
        return place;
    }

    private static Matcher matched(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text.strip());
        if (!matcher.matches()) throw invalid("expected " + pattern);
        return matcher;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
