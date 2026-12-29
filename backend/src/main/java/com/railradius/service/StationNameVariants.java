package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The forms of a station name that search matches against. Names stay in the local language ("Köln Hbf"), but
 * people also type them without accents ("koln"), in German spelling ("koeln") or translated ("cologne").
 */
final class StationNameVariants {

    private static final String ALIAS_RESOURCE = "/station-aliases.txt";
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern STATION_WORD =
            Pattern.compile("(?:(?:haupt|nord|sud|ost|west)?bahnhof|hbf)(?: \\(?tief\\)?)?");
    /** Letters that NFD does not split into a base letter plus accent. */
    private static final Map<String, String> UNSPLIT_LETTERS = Map.of(
            "ß", "ss", "ø", "o", "ł", "l", "đ", "d", "æ", "ae", "œ", "oe", "ı", "i");
    private static final Map<String, String> GERMAN_UMLAUTS = Map.of("ä", "ae", "ö", "oe", "ü", "ue");
    // Last, as the constructor runs while the class is being set up
    static final StationNameVariants APP = new StationNameVariants();

    private record CityAlias(String localName, Pattern localWord, List<String> translations) {}

    private final List<CityAlias> cityAliases;

    StationNameVariants() {
        cityAliases = ResourceLines.read(ALIAS_RESOURCE).stream().map(StationNameVariants::parseCityAlias).toList();
    }

    /** The text without accents and other marks on its letters, decomposed. */
    static String withoutMarks(String text) {
        return MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("");
    }

    /** Whether a name says no place, as Stuttgart's in the German feed: "Hauptbahnhof". */
    static boolean isOnlyAStationWord(String name) {
        return STATION_WORD.matcher(fold(name)).matches();
    }

    /** Lowercase, without accents, single spaces. Applied to names and queries alike. */
    static String fold(String text) {
        String folded = withoutMarks(text.toLowerCase(Locale.ROOT));
        return WHITESPACE.matcher(replaceAll(folded, UNSPLIT_LETTERS)).replaceAll(" ").strip();
    }

    /** The folded name first, then its German spelling and its forms with translated city names, without repeats. */
    List<String> variants(String name) {
        String folded = fold(name);
        Set<String> variants = new LinkedHashSet<>();
        variants.add(folded);
        // Composed first: a feed may write an umlaut as a letter and a mark
        String composed = Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        variants.add(fold(replaceAll(composed, GERMAN_UMLAUTS)));
        for (CityAlias alias : cityAliases) {
            if (!folded.contains(alias.localName())) continue;
            Matcher matcher = alias.localWord().matcher(folded);
            if (!matcher.find()) continue;
            for (String translation : alias.translations()) {
                variants.add(matcher.replaceAll(Matcher.quoteReplacement(translation)));
            }
        }
        return List.copyOf(variants);
    }

    private static String replaceAll(String text, Map<String, String> replacements) {
        String result = text;
        for (Map.Entry<String, String> replacement : replacements.entrySet()) {
            result = result.replace(replacement.getKey(), replacement.getValue());
        }
        return result;
    }

    /** A regex for the text where no letter or digit touches it. */
    static String wholeWordRegex(String text) {
        return "(?<![\\p{L}\\p{N}])" + Pattern.quote(text) + "(?![\\p{L}\\p{N}])";
    }

    // Format: local;translation[;translation...]. A whole-word match keeps "wien" out of "wiener neustadt".
    private static CityAlias parseCityAlias(String line) {
        List<String> names = ResourceLines.fields(line).stream().map(StationNameVariants::fold).toList();
        if (names.size() < 2) throw new IllegalStateException("City alias without translation: " + line);
        String localName = names.getFirst();
        Pattern localWord = Pattern.compile(wholeWordRegex(localName));
        return new CityAlias(localName, localWord, names.subList(1, names.size()));
    }
}
