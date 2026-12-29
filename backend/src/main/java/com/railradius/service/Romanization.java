package com.railradius.service;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Latin spellings of Cyrillic and Greek station and place names (#205), by the official romanization of the
 * station's country: Bulgarian streamlined system, Serbian Latin alphabet, Macedonian and Ukrainian national systems,
 * Greek ELOT 743. Other Cyrillic gets the Bulgarian system plus the letters of the other alphabets. Other scripts
 * (Han, Georgian, …) come back unchanged. Tables of our own rather than ICU4J: five small alphabets need no 13 MB
 * library, and each country gets its own official system.
 */
final class Romanization {

    private static final Pattern LATIN_LETTER = Pattern.compile("\\p{IsLatin}");
    private static final Pattern GREEK_LETTER = Pattern.compile("\\p{IsGreek}");
    private static final Pattern BULGARIAN_FINAL_IYA = Pattern.compile("(?<=[iI])([yY])([aA])\\b");

    // Bulgarian streamlined system, plus the letters of the other Cyrillic alphabets
    private static final Map<Character, String> CYRILLIC = Map.ofEntries(
            Map.entry('а', "a"), Map.entry('б', "b"), Map.entry('в', "v"), Map.entry('г', "g"), Map.entry('д', "d"),
            Map.entry('е', "e"), Map.entry('ж', "zh"), Map.entry('з', "z"), Map.entry('и', "i"), Map.entry('й', "y"),
            Map.entry('к', "k"), Map.entry('л', "l"), Map.entry('м', "m"), Map.entry('н', "n"), Map.entry('о', "o"),
            Map.entry('п', "p"), Map.entry('р', "r"), Map.entry('с', "s"), Map.entry('т', "t"), Map.entry('у', "u"),
            Map.entry('ф', "f"), Map.entry('х', "h"), Map.entry('ц', "ts"), Map.entry('ч', "ch"),
            Map.entry('ш', "sh"), Map.entry('щ', "sht"), Map.entry('ъ', "a"), Map.entry('ь', "y"),
            Map.entry('ю', "yu"), Map.entry('я', "ya"), Map.entry('ё', "yo"), Map.entry('ы', "y"),
            Map.entry('э', "e"), Map.entry('є', "ye"), Map.entry('і', "i"), Map.entry('ђ', "dj"),
            Map.entry('ј', "j"), Map.entry('љ', "lj"), Map.entry('њ', "nj"), Map.entry('ћ', "c"),
            Map.entry('џ', "dz"));
    private static final Map<Character, String> SERBIAN = with(CYRILLIC, Map.ofEntries(
            Map.entry('ђ', "đ"), Map.entry('ж', "ž"), Map.entry('ћ', "ć"), Map.entry('ц', "c"), Map.entry('ч', "č"),
            Map.entry('џ', "dž"), Map.entry('ш', "š")));
    private static final Map<Character, String> MACEDONIAN = with(CYRILLIC, Map.ofEntries(
            Map.entry('ѓ', "gj"), Map.entry('ѕ', "dz"), Map.entry('ќ', "kj"), Map.entry('ц', "c"),
            Map.entry('џ', "dj")));
    private static final Map<Character, String> UKRAINIAN = with(CYRILLIC, Map.ofEntries(
            Map.entry('г', "h"), Map.entry('ґ', "g"), Map.entry('є', "ie"), Map.entry('и', "y"), Map.entry('ї', "i"),
            Map.entry('й', "i"), Map.entry('х', "kh"), Map.entry('щ', "shch"), Map.entry('ь', ""),
            Map.entry('ю', "iu"), Map.entry('я', "ia"), Map.entry('\'', ""), Map.entry('ʼ', ""),
            Map.entry('’', "")));
    // Ukrainian national system: these letters start a word differently
    private static final Map<Character, String> UKRAINIAN_WORD_START = Map.of(
            'є', "ye", 'ї', "yi", 'й', "y", 'ю', "yu", 'я', "ya");
    // ELOT 743, letter by letter; the digraphs are handled before
    private static final Map<Character, String> GREEK = Map.ofEntries(
            Map.entry('α', "a"), Map.entry('β', "v"), Map.entry('γ', "g"), Map.entry('δ', "d"), Map.entry('ε', "e"),
            Map.entry('ζ', "z"), Map.entry('η', "i"), Map.entry('θ', "th"), Map.entry('ι', "i"), Map.entry('κ', "k"),
            Map.entry('λ', "l"), Map.entry('μ', "m"), Map.entry('ν', "n"), Map.entry('ξ', "x"), Map.entry('ο', "o"),
            Map.entry('π', "p"), Map.entry('ρ', "r"), Map.entry('σ', "s"), Map.entry('ς', "s"), Map.entry('τ', "t"),
            Map.entry('υ', "y"), Map.entry('φ', "f"), Map.entry('χ', "ch"), Map.entry('ψ', "ps"),
            Map.entry('ω', "o"));
    private static final Set<Character> GREEK_VOICELESS = Set.of('θ', 'κ', 'ξ', 'π', 'σ', 'ς', 'τ', 'φ', 'χ', 'ψ');
    private static final Map<String, Map<Character, String>> CYRILLIC_BY_COUNTRY = Map.of(
            "RS", SERBIAN, "BA", SERBIAN, "ME", SERBIAN, "MK", MACEDONIAN, "UA", UKRAINIAN);

    private Romanization() {
    }

    static boolean hasLatinLetter(String text) {
        return LATIN_LETTER.matcher(text).find();
    }

    /**
     * The text in Latin letters by the romanization of the country (ISO code, may be null); text that has a Latin
     * letter already comes back unchanged.
     */
    static String romanize(String text, String country) {
        if (hasLatinLetter(text)) return text;
        if (GREEK_LETTER.matcher(text).find()) return greek(text);
        Map<Character, String> table = country == null ? CYRILLIC
                : CYRILLIC_BY_COUNTRY.getOrDefault(country, CYRILLIC);
        String latin = byLetter(text, table, table == UKRAINIAN ? UKRAINIAN_WORD_START : Map.of());
        // Bulgarian: "ия" at the end of a word is "ia" (София → Sofia)
        return "BG".equals(country) ? BULGARIAN_FINAL_IYA.matcher(latin).replaceAll("$2") : latin;
    }

    /** Lower-case Cyrillic letter by letter with the default table, for comparing folded names. */
    static String romanizeFolded(String folded) {
        return byLetter(folded, CYRILLIC, Map.of());
    }

    private static String byLetter(String text, Map<Character, String> table, Map<Character, String> wordStart) {
        StringBuilder latin = new StringBuilder(text.length() + text.length() / 2);
        for (int i = 0; i < text.length(); i++) {
            char lower = Character.toLowerCase(text.charAt(i));
            String letters = startsWord(text, i) && wordStart.containsKey(lower)
                    ? wordStart.get(lower) : table.get(lower);
            append(latin, text, i, i + 1, letters);
        }
        return latin.toString();
    }

    private static String greek(String text) {
        // Accents (tonos, dialytika) are dropped; the name has no Latin letter they could belong to
        String plain = StationNameVariants.withoutMarks(text);
        StringBuilder latin = new StringBuilder(plain.length() + plain.length() / 2);
        for (int i = 0; i < plain.length(); i++) {
            char lower = Character.toLowerCase(plain.charAt(i));
            String pair = greekPair(lower, lowerAt(plain, i + 1), lowerAt(plain, i + 2), startsWord(plain, i));
            int end = pair != null ? i + 2 : i + 1;
            append(latin, plain, i, end, pair != null ? pair : GREEK.get(lower));
            i = end - 1;
        }
        return latin.toString();
    }

    private static boolean startsWord(String text, int index) {
        return index == 0 || !Character.isLetter(text.charAt(index - 1));
    }

    /**
     * Appends the letters that spell what stands from start to end, in the case of the letter at start; that letter as
     * it is if there are none.
     */
    private static void append(StringBuilder latin, String text, int start, int end, String letters) {
        char c = text.charAt(start);
        if (letters == null) {
            latin.append(c);
        } else {
            latin.append(c == Character.toLowerCase(c) ? letters : upper(letters, inCapitals(text, start, end)));
        }
    }

    /** Whether the letter at start is in a word in capitals: the letter before it or the one at next is upper case. */
    private static boolean inCapitals(String text, int start, int next) {
        return start > 0 && Character.isUpperCase(text.charAt(start - 1))
                || next < text.length() && Character.isUpperCase(text.charAt(next));
    }

    /** The letter at the index in lower case, a space past the end. */
    private static char lowerAt(String text, int index) {
        return index < text.length() ? Character.toLowerCase(text.charAt(index)) : ' ';
    }

    /** ELOT 743's two-letter spellings, or null if the two letters are spelled one by one. */
    private static String greekPair(char first, char second, char after, boolean startsWord) {
        if (first == 'ο' && second == 'υ') return "ou";
        if ((first == 'α' || first == 'ε' || first == 'η') && second == 'υ') {
            boolean voiceless = GREEK_VOICELESS.contains(after) || !Character.isLetter(after);
            return GREEK.get(first) + (voiceless ? "f" : "v");
        }
        if (first == 'γ' && second == 'γ') return "ng";
        if (first == 'γ' && second == 'ξ') return "nx";
        if (first == 'γ' && second == 'χ') return "nch";
        if (first == 'μ' && second == 'π') return startsWord ? "b" : "mp";
        if (first == 'ν' && second == 'τ') return startsWord ? "d" : "nt";
        return null;
    }

    /** "Zh" before a lower-case letter, "ZH" in a word in capitals. */
    private static String upper(String letters, boolean wordInCapitals) {
        if (letters.isEmpty() || wordInCapitals) return letters.toUpperCase(Locale.ROOT);
        return Character.toUpperCase(letters.charAt(0)) + letters.substring(1);
    }

    private static Map<Character, String> with(Map<Character, String> base, Map<Character, String> overrides) {
        Map<Character, String> table = new HashMap<>(base);
        table.putAll(overrides);
        return Map.copyOf(table);
    }
}
