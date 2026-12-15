package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Feeds whose names hold two languages in one field, "local;English", from {@code two-language-names.txt} (#244):
 * Thailand's national feed, in its stop, agency and headsign names. A stop keeps its local name with the English one
 * as its translation, so it shows the English one like any feed with {@code translations.txt}; an operator or
 * headsign is the English one. A rule may name words a stop name starts with in both languages, which are dropped:
 * in a feed of all modes, the operator's or line's ("SRT", "ARL").
 */
final class TwoLanguageNames {

    private static final String RESOURCE = "/two-language-names.txt";
    private static final String SEPARATOR = ";";

    /** One stop's name in its two languages; english is null where the field holds one name only. */
    record StopName(String local, String english) {}

    // source -> the words its stop names may start with
    private final Map<String, List<String>> prefixesBySource;

    TwoLanguageNames() {
        // Format: source[;prefix...]
        prefixesBySource = ResourceLines.read(RESOURCE).stream()
                .map(line -> Arrays.stream(line.split(SEPARATOR)).map(String::strip).toList())
                .collect(Collectors.toUnmodifiableMap(List::getFirst, fields -> fields.subList(1, fields.size())));
    }

    /** The stop's name in its two languages, empty if the source's names hold one language. */
    Optional<StopName> stopName(String source, String name) {
        List<String> prefixes = prefixesBySource.get(source);
        if (prefixes == null || name == null) return Optional.empty();
        int separator = name.lastIndexOf(SEPARATOR);
        if (separator < 0) return Optional.of(new StopName(withoutPrefix(name, prefixes), null));
        return Optional.of(new StopName(withoutPrefix(name.substring(0, separator), prefixes),
                withoutPrefix(name.substring(separator + 1), prefixes)));
    }

    /** An agency or headsign name: the English one in a source whose names hold two languages, else the name. */
    String english(String source, String name) {
        if (name == null || !prefixesBySource.containsKey(source)) return name;
        return name.substring(name.lastIndexOf(SEPARATOR) + 1).strip();
    }

    private static String withoutPrefix(String name, List<String> prefixes) {
        String stripped = name.strip();
        return prefixes.stream()
                .filter(prefix -> stripped.startsWith(prefix + " "))
                .findFirst()
                .map(prefix -> stripped.substring(prefix.length()).strip())
                .orElse(stripped);
    }
}
