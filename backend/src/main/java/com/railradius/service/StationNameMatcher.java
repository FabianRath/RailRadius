package com.railradius.service;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Compares the names of two nearby stations of different feeds, which spell the same station differently: in
 * Cyrillic or Latin ("Пловдив" / "PLOVDIV"), with or without words like "station" ("Split željeznički kolodvor"),
 * abbreviated ("BOLOGNA C.LE") or translated ("Padua" / "PADOVA"). Names are compared as sets of words; two words
 * match when they are equal or differ by a typo-sized edit. Remembers the words of every name it was asked about.
 */
final class StationNameMatcher {

    private static final Pattern WORD_SEPARATORS = Pattern.compile("[\\s\\p{Punct}]+");
    // Feeds mark their stops abroad with the country: "Apach(fr)", "Croix Wasquehal (FR)"
    private static final Pattern COUNTRY_SUFFIX = Pattern.compile("\\s*\\(\\p{Alpha}{2}\\)\\s*$");
    // Italian feeds abbreviate "Centrale"; the dot would otherwise split it into two words
    private static final Pattern CENTRALE_ABBREVIATION = Pattern.compile("(?<![a-z])c\\.le(?![a-z])");
    // "Praha hl.n." is "Praha hlavní nádraží"
    private static final Pattern HLAVNI_NADRAZI_ABBREVIATION = Pattern.compile("(?<![a-z])hl\\. ?n\\.?(?![a-z])");
    /**
     * Words that say "station", and link words; they don't tell two stations of one place apart. "tsentralna" is
     * from the Bulgarian "Централна гара" (central station), the name of each city's main station.
     */
    private static final Set<String> GENERIC_WORDS = Set.of(
            "station", "stazione", "gare", "gara", "bahnhof", "bf", "railway", "kolodvor", "zeleznicki", "estacion",
            "estacao", "dworzec", "przystanek", "zastavka", "zast", "nadrazi", "tsentralna", "di", "de", "del",
            "della", "du");
    private static final Map<String, String> SYNONYMS = Map.of(
            "hbf", "hauptbahnhof", "aeroporto", "airport", "aeroport", "airport", "aeropuerto", "airport",
            "flughafen", "airport", "lotnisko", "airport");
    // Unlike the other words for a station, they tell a halt from the station of the same place
    private static final Set<String> HALT_WORDS = Set.of("przystanek", "zastavka", "zast");
    // German compounds like "Ostbf" (Ostbahnhof)
    private static final String BAHNHOF_ABBREVIATION = "bf";
    private static final String BAHNHOF = "bahnhof";
    // Danish and German spellings without ø/ä/ö/ü ("Koebenhavn")
    private static final Map<String, String> VOWEL_DIGRAPHS = Map.of("oe", "o", "ae", "a", "ue", "u");
    // Shorter words must match exactly: "Bari" and "Bra" are different places
    private static final int MIN_LENGTH_FOR_ONE_EDIT = 5;
    private static final int MIN_LENGTH_FOR_TWO_EDITS = 8;

    // By name: a rule compares a station with every one near it
    private final Map<String, List<Set<String>>> wordSets = new ConcurrentHashMap<>();

    /**
     * Jaccard similarity of the two names' word sets (0 to 1), with matching words counted as shared. The best
     * value over the names' translated forms.
     */
    double similarity(String name1, String name2) {
        double best = 0.0;
        for (Set<String> words1 : wordSets(name1)) {
            for (Set<String> words2 : wordSets(name2)) {
                int matched = sharedWords(words1, words2);
                best = Math.max(best, (double) matched / (words1.size() + words2.size() - matched));
            }
        }
        return best;
    }

    /** Whether every word of one name matches a word of the other ("Split" in "Split željeznički kolodvor"). */
    boolean oneContainsTheOther(String name1, String name2) {
        return anyForms(name1, name2, (words1, words2) -> words1.size() <= words2.size()
                ? allMatched(words1, words2) : allMatched(words2, words1));
    }

    /** Whether every word of each name matches a word of the other, ignoring a country in brackets at the end. */
    boolean sameName(String name1, String name2) {
        if (name1 == null || name2 == null) return false;
        return anyForms(COUNTRY_SUFFIX.matcher(name1).replaceFirst(""), COUNTRY_SUFFIX.matcher(name2).replaceFirst(""),
                (words1, words2) -> allMatched(words1, words2) && allMatched(words2, words1));
    }

    /** Whether the test holds for any pair of the two names' translated forms. */
    private boolean anyForms(String name1, String name2, BiPredicate<Set<String>, Set<String>> holds) {
        List<Set<String>> forms2 = wordSets(name2);
        return wordSets(name1).stream()
                .anyMatch(words1 -> forms2.stream().anyMatch(words2 -> holds.test(words1, words2)));
    }

    /** Whether one feed means one station by the two names: "Bělá u Staré Paky" and "… zastávka" are two. */
    boolean sameStationOfOneFeed(String name1, String name2) {
        return sameName(name1, name2) && isHalt(name1) == isHalt(name2);
    }

    /** Whether a folded word says "station" or only links others, so it doesn't tell two stations of a place apart. */
    static boolean isGeneric(String word) {
        return GENERIC_WORDS.contains(word);
    }

    private static boolean isHalt(String name) {
        String folded = Romanization.romanizeFolded(StationNameVariants.fold(name));
        return Arrays.stream(WORD_SEPARATORS.split(folded)).anyMatch(HALT_WORDS::contains);
    }

    private List<Set<String>> wordSets(String name) {
        if (name == null) return List.of();
        return wordSets.computeIfAbsent(name, key -> StationNameVariants.APP.variants(key).stream()
                .map(StationNameMatcher::words).filter(words -> !words.isEmpty()).toList());
    }

    private static Set<String> words(String foldedName) {
        String name = CENTRALE_ABBREVIATION.matcher(Romanization.romanizeFolded(foldedName)).replaceAll("centrale");
        name = HLAVNI_NADRAZI_ABBREVIATION.matcher(name).replaceAll("hlavni nadrazi");
        return Arrays.stream(WORD_SEPARATORS.split(name))
                .map(StationNameMatcher::normalizeWord)
                .filter(word -> !word.isEmpty() && !GENERIC_WORDS.contains(word))
                .collect(Collectors.toSet());
    }

    private static String normalizeWord(String word) {
        String normalized = SYNONYMS.getOrDefault(word, word);
        if (normalized.endsWith(BAHNHOF_ABBREVIATION) && normalized.length() > BAHNHOF_ABBREVIATION.length()) {
            normalized = normalized.substring(0, normalized.length() - BAHNHOF_ABBREVIATION.length()) + BAHNHOF;
        }
        for (Map.Entry<String, String> digraph : VOWEL_DIGRAPHS.entrySet()) {
            normalized = normalized.replace(digraph.getKey(), digraph.getValue());
        }
        return normalized;
    }

    // Several words of one name can match the same word of the other, so count from both sides
    private static int sharedWords(Set<String> words1, Set<String> words2) {
        return Math.min(wordsWithMatch(words1, words2), wordsWithMatch(words2, words1));
    }

    private static int wordsWithMatch(Set<String> words, Set<String> others) {
        return (int) words.stream().filter(word -> hasMatch(word, others)).count();
    }

    private static boolean allMatched(Set<String> words, Set<String> others) {
        return words.stream().allMatch(word -> hasMatch(word, others));
    }

    private static boolean hasMatch(String word, Set<String> others) {
        return others.stream().anyMatch(other -> wordsMatch(word, other));
    }

    // Typos and transliterations differ inside a word; a different first letter is a different word
    // ("Errenteria" is not "Renteria")
    private static boolean wordsMatch(String word1, String word2) {
        if (word1.equals(word2)) return true;
        if (word1.charAt(0) != word2.charAt(0)) return false;
        int shorter = Math.min(word1.length(), word2.length());
        int maxEdits = shorter >= MIN_LENGTH_FOR_TWO_EDITS ? 2 : shorter >= MIN_LENGTH_FOR_ONE_EDIT ? 1 : 0;
        // The distance is at least the difference of the lengths
        return maxEdits > 0 && Math.abs(word1.length() - word2.length()) <= maxEdits
                && editDistance(word1, word2) <= maxEdits;
    }

    /** Levenshtein distance. */
    private static int editDistance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }
}
