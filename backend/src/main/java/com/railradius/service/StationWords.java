package com.railradius.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The words the station search compares (#399). A name gives every word it may be typed with ("Friedrichstr." also
 * "friedrichstrasse"), so a typed text only has to be split into its own.
 */
final class StationWords {

    private static final Pattern SIGNS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern APOSTROPHES = Pattern.compile("['’`´]");
    // The words of a set mean the same, and feeds and visitors write any of them
    private static final List<Set<String>> SAME_MEANING = List.of(Set.of("hbf", "hb", "hauptbahnhof"),
            Set.of("bf", "bhf", "bahnhof"), Set.of("st", "sankt", "saint"));
    private static final String STREET_ABBREVIATION = "str";
    private static final String STREET = "strasse";
    // Names leave them out as they do the generic words of the merge rules ("Zürich Hbf", "Frankfurt am Main")
    private static final Set<String> LEFT_OUT_WORDS = Set.of("hbf", "hb", "hauptbahnhof", "bhf", "central", "am");
    // Enough to tell any station; each word costs a look at the whole index when a typing error is looked for
    private static final int MAX_TYPED_WORDS = 6;
    // In a shorter word another letter makes another place ("Bar", "Bari"), unless other words name it ("Köln Hbd")
    private static final int MIN_LENGTH_WITH_ERROR = 4;
    private static final int MIN_LENGTH_WITH_ERROR_BESIDE_OTHERS = 2;

    private StationWords() {
    }

    /** Every word the name (folded, {@link StationNameVariants#fold}) may be typed with. */
    static Set<String> ofName(String name) {
        Set<String> words = new HashSet<>();
        // "L'Aquila" is typed as "aquila", "l aquila" and "laquila", "King's Cross" as "kings cross"
        Stream.of(name, withoutApostrophes(name)).flatMap(StationWords::split).forEach(word -> {
            words.add(word);
            SAME_MEANING.stream().filter(same -> same.contains(word)).forEach(words::addAll);
            if (word.endsWith(STREET_ABBREVIATION)) {
                words.add(word.substring(0, word.length() - STREET_ABBREVIATION.length()) + STREET);
            }
        });
        return words;
    }

    /** The words of a typed text, without repeats. */
    static List<String> ofQuery(String query) {
        return split(withoutApostrophes(StationNameVariants.fold(query))).distinct().limit(MAX_TYPED_WORDS).toList();
    }

    /** The typed words that say which place is meant; all of them if none does. */
    static List<String> namingAPlace(List<String> typed) {
        List<String> naming = typed.stream()
                .filter(word -> !LEFT_OUT_WORDS.contains(word) && !StationNameMatcher.isGeneric(word)).toList();
        return naming.isEmpty() ? typed : naming;
    }

    /** Whether a typing error may be looked for in the typed word, which has other words beside it or not. */
    static boolean mayHaveError(String typed, boolean besideOthers) {
        return typed.length() >= (besideOthers ? MIN_LENGTH_WITH_ERROR_BESIDE_OTHERS : MIN_LENGTH_WITH_ERROR);
    }

    /**
     * Whether the word is the typed one but for one typing error (a letter missing, added or wrong, or two next to
     * each other swapped).
     * @param whole false if the word may go on after the typed letters
     */
    static boolean isWithError(String typed, String word, boolean whole) {
        int extraLetters = word.length() - typed.length();
        if (extraLetters < -1 || whole && extraLetters > 1) return false;
        int shorter = Math.min(typed.length(), word.length());
        int at = 0;
        while (at < shorter && typed.charAt(at) == word.charAt(at)) at++;
        boolean isSwapped = at + 1 < shorter
                && typed.charAt(at) == word.charAt(at + 1) && typed.charAt(at + 1) == word.charAt(at);
        return goesOnAlike(typed, at, word, at + 1, whole)
                || goesOnAlike(typed, at + 1, word, at, whole)
                || goesOnAlike(typed, at + 1, word, at + 1, whole)
                || isSwapped && goesOnAlike(typed, at + 2, word, at + 2, whole);
    }

    private static boolean goesOnAlike(String typed, int typedFrom, String word, int wordFrom, boolean whole) {
        int left = typed.length() - typedFrom;
        return left >= 0 && word.regionMatches(wordFrom, typed, typedFrom, left)
                && (!whole || word.length() == wordFrom + left);
    }

    private static Stream<String> split(String text) {
        return SIGNS.splitAsStream(text).filter(word -> !word.isEmpty());
    }

    private static String withoutApostrophes(String text) {
        return APOSTROPHES.matcher(text).replaceAll("");
    }
}
