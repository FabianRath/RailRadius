package com.railradius.service;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The bare number of a trip's train, the same in every feed that has the train ("EC 99", "000099" and "99" are 99), to
 * recognise a train that feeds cut in two. Empty where the feed gives none, or only the number of a line.
 */
final class TrainNumber {

    // The first number: Polish trains that change theirs on the way are "28104/5". With its letter, as the Swiss feed
    // tells TGVs apart by it: 612B runs from Mulhouse to Paris, 612E from Paris to Frasne
    private static final Pattern FIRST_NUMBER = Pattern.compile("(\\d+)\\p{L}?");
    private static final Pattern LEADING_ZEROS = Pattern.compile("^0+(?=\\d)");
    // MÁV and CFR name the route after the train: "EN 476 METROPOL", "IR 1821", "37630"
    private static final Pattern ROUTE_OF_ONE_TRAIN = Pattern.compile("(?:\\p{L}[\\p{L}-]*\\s+)?0*(\\d{3,6})(?:\\s.*)?");
    private static final Pattern NUMBER_ONLY = Pattern.compile("0*(\\d{3,6})");
    // Below it a number is a line's ("S 8", Swiss "5" for the IC5), unless its category numbers trains that low
    private static final int MIN_DIGITS = 3;
    // The German feed numbers Czech trains "1700007", two of them alike; no listed feed's real numbers are as long
    private static final int MAX_DIGITS = 6;
    private static final Pattern LETTERS = Pattern.compile("^\\p{L}+");
    private static final Set<String> SHORT_NUMBER_CATEGORIES =
            Set.of("EC", "ECE", "EN", "ES", "ICE", "IC", "NJ", "RJ", "RJX", "TGV", "EX");

    private TrainNumber() {}

    static Optional<String> of(TripInfo info, String routeName) {
        if (info.trainNumber() != null) return fromTrip(info.trainNumber(), routeName);
        // SNCF has the number as the headsign
        Matcher headsign = NUMBER_ONLY.matcher(info.headsign() == null ? "" : info.headsign());
        if (headsign.matches()) return Optional.of(headsign.group(1));
        return ofRoute(routeName);
    }

    /** The number in a route's name, a train's where the feed names its routes after trains. */
    static Optional<String> ofRoute(String routeName) {
        Matcher route = ROUTE_OF_ONE_TRAIN.matcher(routeName == null ? "" : routeName);
        return route.matches() ? Optional.of(route.group(1)) : Optional.empty();
    }

    private static Optional<String> fromTrip(String trainNumber, String routeName) {
        Matcher matcher = FIRST_NUMBER.matcher(trainNumber);
        if (!matcher.find()) return Optional.empty();
        String number = LEADING_ZEROS.matcher(matcher.group()).replaceFirst("");
        int digits = LEADING_ZEROS.matcher(matcher.group(1)).replaceFirst("").length();
        if (digits > MAX_DIGITS) return Optional.empty();
        boolean enough = digits >= MIN_DIGITS || hasShortNumbers(category(trainNumber))
                || routeName != null && hasShortNumbers(routeName);
        return enough ? Optional.of(number) : Optional.empty();
    }

    /** Whatever the case: the Czech feed writes "rj 55" and "Ex 1". */
    private static boolean hasShortNumbers(String category) {
        return SHORT_NUMBER_CATEGORIES.contains(category.toUpperCase(Locale.ROOT));
    }

    private static String category(String trainNumber) {
        Matcher letters = LETTERS.matcher(trainNumber);
        return letters.find() ? letters.group() : "";
    }
}
