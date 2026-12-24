package com.railradius.service;

import com.railradius.util.ResourceLines;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Where each feed is downloaded from, as listed in the local {@code gtfs-feeds.txt}. The file is kept out of git so
 * the download URLs aren't published; without it no feed has a download URL.
 */
@Slf4j
@Component
public class FeedRegistry {

    private static final int MIN_FIELDS = 2;
    private static final int MAX_FIELDS = 3;
    private static final String HEADER_SEPARATOR = "\\|";
    private static final String HEADER_NAME_SEPARATOR = ":";
    private static final String HOLD = "hold";
    private static final int HOLD_FIELDS = 4;

    // For publishers that put the timetable year in the file name, so the URL needn't be edited every December
    private static final String TIMETABLE_YEAR = "{timetable-year}";

    /** One download location; {@code headers} are sent with the request. */
    record FeedUrl(String url, Map<String, String> headers) {

        /** This location with {@code {timetable-year}} in the URL filled in for {@code day}. */
        FeedUrl on(LocalDate day) {
            return new FeedUrl(url.replace(TIMETABLE_YEAR, String.valueOf(timetableYear(day))), headers);
        }
    }

    /** A feed whose zip stays as it is up to and including {@code until}, as its publisher's new one is worse. */
    record FeedHold(LocalDate until, String reason) {}

    /** One registered feed; {@code urls} in the order they are tried, never empty; {@code hold} null without one. */
    record FeedSource(String source, List<FeedUrl> urls, FeedHold hold) {

        /** Empty once the hold has ended, so a forgotten one doesn't keep a feed from being updated. */
        Optional<FeedHold> holdOn(LocalDate day) {
            return Optional.ofNullable(hold).filter(held -> !day.isAfter(held.until()));
        }
    }

    private final Map<String, FeedSource> feeds;

    public FeedRegistry(@Value("${railradius.feeds.registry-file:config/gtfs-feeds.txt}") String registryFile) {
        Path file = Path.of(registryFile);
        if (Files.isRegularFile(file)) {
            feeds = parseAll(ResourceLines.read(file));
            log.info("Download URLs of {} feeds from {}", feeds.size(), file.toAbsolutePath());
        } else {
            feeds = Map.of();
            log.info("No feed list at {}: the update center has no download URLs", file.toAbsolutePath());
        }
    }

    /**
     * The European timetable year: 2027 starts in December 2026, on the day after the second Saturday. That is not
     * always the second Sunday: in 2024, December began on a Sunday and the timetable changed on the 15th.
     */
    private static int timetableYear(LocalDate day) {
        LocalDate secondSaturday = LocalDate.of(day.getYear(), Month.DECEMBER, 1)
                .with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.SATURDAY));
        return day.isAfter(secondSaturday) ? day.getYear() + 1 : day.getYear();
    }

    Optional<FeedSource> of(String source) {
        return Optional.ofNullable(feeds.get(source));
    }

    Set<String> sources() {
        return feeds.keySet();
    }

    Collection<FeedSource> all() {
        return feeds.values();
    }

    /** A source on several lines gets their URLs as fallbacks, in line order. */
    static Map<String, FeedSource> parseAll(List<String> lines) {
        Map<String, List<FeedUrl>> urlsBySource = new LinkedHashMap<>();
        Map<String, FeedHold> holdBySource = new HashMap<>();
        for (String line : lines) {
            List<String> fields = Arrays.stream(line.split(";")).map(String::strip).toList();
            if (fields.size() < MIN_FIELDS) throw new IllegalStateException("Invalid feed line " + named(line));
            if (fields.get(1).equals(HOLD)) {
                holdBySource.put(fields.getFirst(), hold(fields, line));
            } else {
                urlsBySource.computeIfAbsent(fields.getFirst(), source -> new ArrayList<>()).add(url(fields, line));
            }
        }
        if (!urlsBySource.keySet().containsAll(holdBySource.keySet())) {
            throw new IllegalStateException("Hold for a feed without a download URL, among " + holdBySource.keySet());
        }
        return urlsBySource.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                entry -> new FeedSource(entry.getKey(), List.copyOf(entry.getValue()),
                        holdBySource.get(entry.getKey()))));
    }

    /** Without the rest of the line, as an address can hold a key, and these messages are logged and mailed. */
    private static String named(String line) {
        return "of " + line.split(";", 2)[0].strip();
    }

    // Format: source;url[;Header: value|Header: value]
    private static FeedUrl url(List<String> fields, String line) {
        if (fields.size() > MAX_FIELDS) throw new IllegalStateException("Invalid feed line " + named(line));
        return new FeedUrl(fields.get(1), fields.size() < MAX_FIELDS ? Map.of() : headers(fields.get(2), line));
    }

    // Format: source;hold;last day;reason
    private static FeedHold hold(List<String> fields, String line) {
        if (fields.size() != HOLD_FIELDS) throw new IllegalStateException("Invalid hold line " + named(line));
        try {
            return new FeedHold(LocalDate.parse(fields.get(2)), fields.get(3));
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("Invalid last day in hold line " + named(line), e);
        }
    }

    private static Map<String, String> headers(String text, String line) {
        Map<String, String> headers = new HashMap<>();
        for (String header : text.split(HEADER_SEPARATOR)) {
            String[] nameAndValue = header.split(HEADER_NAME_SEPARATOR, 2);
            if (nameAndValue.length != 2) throw new IllegalStateException("Invalid header in feed line " + named(line));
            headers.put(nameAndValue[0].strip(), nameAndValue[1].strip());
        }
        return Map.copyOf(headers);
    }
}
