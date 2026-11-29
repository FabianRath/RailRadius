package com.railradius.service;

import java.io.IOException;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/**
 * Turns the station names of a feed that writes them in capitals ("MILANO PORTA GARIBALDI", Trenitalia, TCDD, Ouigo)
 * into title case ("Milano Porta Garibaldi"). Only such feeds: in the others a name in capitals is an acronym
 * ("ASDA") that has to stay as it is.
 */
final class StationNameCasing {

    // Over half the feed's names in capitals: the feed writes all of them that way, not a few acronyms
    private static final double CAPITALS_FEED_SHARE = 0.5;
    // Joining words written lower case inside a name ("Reggio di Calabria", "Monteroni d'Arbia", "Camp de Tarragona")
    private static final Set<String> JOINING_WORDS = Set.of(
            "di", "d", "del", "della", "delle", "dello", "dei", "degli", "da", "dal", "dalla", "e", "sul", "sulla", "de");

    private static final StationNameCasing UNCHANGED = new StationNameCasing(false, Locale.ROOT);

    private final boolean capitalsFeed;
    private final Locale locale;

    private StationNameCasing(boolean capitalsFeed, Locale locale) {
        this.capitalsFeed = capitalsFeed;
        this.locale = locale;
    }

    /** The casing for a feed with these stop names, in the language its agency.txt names (Turkish has its own i). */
    static StationNameCasing of(ZipFile zipFile, Collection<String> stopNames) throws IOException {
        long cased = stopNames.stream().filter(StationNameCasing::hasLetters).count();
        long capitals = stopNames.stream().filter(StationNameCasing::hasLetters)
                .filter(StationNameCasing::inCapitals).count();
        if (cased == 0 || capitals <= cased * CAPITALS_FEED_SHARE) return UNCHANGED;
        return new StationNameCasing(true, agencyLocale(zipFile));
    }

    static StationNameCasing forCapitalsFeed(Locale locale) {
        return new StationNameCasing(true, locale);
    }

    /** The name as the station shows it: title case if the feed writes names in capitals and this one is. */
    String apply(String name) {
        if (!capitalsFeed || name == null || !hasLetters(name) || !inCapitals(name)) return name;
        StringBuilder result = new StringBuilder(name.length());
        int start = 0;
        while (start < name.length()) {
            int end = start;
            while (end < name.length() && isWordChar(name, end)) end++;
            if (end == start) {
                result.append(name.charAt(start++));
                continue;
            }
            result.append(word(name.substring(start, end), start == 0));
            start = end;
        }
        return result.toString();
    }

    private String word(String word, boolean first) {
        // "EU102", "59+108": codes and kilometre marks keep their capitals
        if (word.chars().anyMatch(Character::isDigit)) return word;
        String lower = word.toLowerCase(locale);
        if (!first && JOINING_WORDS.contains(lower)) return lower;
        int firstLength = Character.charCount(lower.codePointAt(0));
        return lower.substring(0, firstLength).toUpperCase(locale) + lower.substring(firstLength);
    }

    private static boolean isWordChar(String name, int index) {
        return Character.isLetterOrDigit(name.charAt(index));
    }

    private static boolean hasLetters(String name) {
        return name != null && name.chars().anyMatch(Character::isLetter);
    }

    private static boolean inCapitals(String name) {
        return name.chars().filter(Character::isLetter).noneMatch(Character::isLowerCase);
    }

    private static Locale agencyLocale(ZipFile zipFile) throws IOException {
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "agency.txt")) {
            int langCol = csv.column("agency_lang");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String lang = field(row, langCol);
                if (lang != null) return Locale.forLanguageTag(lang);
            }
        }
        return Locale.ROOT;
    }
}
