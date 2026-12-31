package com.railradius.service;

import com.railradius.dto.RemovedStation;
import com.railradius.util.FeedFiles;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;

/** Parses the rail part of every {@code gtfs_<source>.zip} in a directory into a {@link RailNetwork}. */
@Component
@Slf4j
public class GtfsFeedLoader {

    private final Executor feedParser;
    private final ParsedFeedCache parsedFeeds;
    // Made after the cache, which has to hash the rule files before they are read
    private final GtfsStopLoader stopLoader;
    private final FeedReader reader;

    /** parsedFeeds: absent in the data refresh, which parses every feed ({@link DataRefresh#BEANS}). */
    GtfsFeedLoader(@Qualifier("gtfsParseExecutor") Executor feedParser, Optional<ParsedFeedCache> parsedFeeds) {
        this.feedParser = feedParser;
        this.parsedFeeds = parsedFeeds.orElseGet(ParsedFeedCache::off);
        this.stopLoader = new GtfsStopLoader();
        this.reader = new FeedReader(stopLoader);
    }

    /**
     * Returns the zips read, in the order they were read. todayEpochDay decides which feeds have expired and run on
     * a rolling calendar ({@link RollingCalendar}).
     */
    List<Path> loadDirectory(Path directory, RailNetwork network, GtfsLoadProgress progress, int todayEpochDay) {
        if (!Files.isDirectory(directory)) throw new IllegalStateException("GTFS directory not found: " + directory);
        List<Path> zips = FeedFiles.zips(directory);
        File[] zipFiles = zips.stream().map(Path::toFile).toArray(File[]::new);
        if (zipFiles.length == 0) throw new IllegalStateException("No .zip files found in: " + directory);
        log.info("Found {} GTFS file(s)", zipFiles.length);
        progress.feedsFound(zipFiles);

        ParsedFeedCache.Load cache = parsedFeeds.startLoad(directory, todayEpochDay);
        List<Step<ParsedFeed>> parsed = parseAll(zipFiles, cache, todayEpochDay);
        // In file-name order, as each feed was once read straight into the network: same calls, same result (#137)
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            progress.feedStarted(zipFile);
            try {
                if (apply(parsed.get(i).join(), network) == 0) {
                    log.warn("{} added no rail connections to the graph; see the messages above", zipFile.getName());
                }
            } catch (Exception e) {
                throwErrorBehind(e);
                log.error("Failed to load {}", zipFile.getName(), e);
            }
            parsed.set(i, null);
            progress.feedFinished(zipFile);
        }
        cache.finish(zipFiles);
        reportUnusedOverrides(network, Arrays.stream(zipFiles).map(f -> FeedFiles.source(f.getName())).toList());
        return zips;
    }

    /** Adds the feed to the network, which takes over its trips; returns the number of legs added. */
    private static int apply(ParsedFeed feed, RailNetwork network) {
        feed.appliedOverrides().forEach(network::addAppliedOverride);
        feed.timespan().ifPresent(span -> network.addFeedTimespan(span, feed.minRunningDays()));
        network.addTrips(feed.trips());
        addRemovedStations(feed, network);
        feed.translatedNames().forEach(network::addTranslatedNames);
        network.addPublishedChangeMinutes(feed.changeMinutes());
        return feed.trips().legCount();
    }

    private static void addRemovedStations(ParsedFeed feed, RailNetwork network) {
        Set<String> reported = new HashSet<>();
        for (RemovedStation station : feed.removed()) {
            if (network.getStation(station.getStopId()) != null || !reported.add(station.getStopId())) continue;
            network.addRemovedStation(station);
        }
        if (!reported.isEmpty()) log.info("  Not rail: {} stops served only by dropped trips", reported.size());
    }

    private void reportUnusedOverrides(RailNetwork network, List<String> loadedSources) {
        Set<String> appliedIds = new HashSet<>();
        network.appliedOverrides().forEach(applied -> appliedIds.add(applied.getStopId()));
        List<String> unused = stopLoader.stationOverrides().stream()
                .filter(override -> loadedSources.contains(override.source()))
                .filter(override -> !appliedIds.contains(
                        GtfsStopLoader.canonicaliseStopId(override.rawStopId(), override.source())))
                .map(override -> override.source() + ":" + override.rawStopId())
                .sorted()
                .toList();
        unused.forEach(id -> log.warn("Station override for {} matched no stop", id));
        network.setUnusedOverrides(unused);
    }

    /**
     * A damaged feed is left out, but running out of memory fails the whole load, so that no store lacks a feed for it.
     * Java can hide the error: closing a stream that fails with the very same one makes an exception of it.
     */
    static void throwErrorBehind(Exception failure) {
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof Error error) throw error;
        }
    }

    /** Starts reading every zip on the parse threads; the steps are in the order of the zips. */
    private List<Step<ParsedFeed>> parseAll(File[] zipFiles, ParsedFeedCache.Load cache, int todayEpochDay) {
        List<Step<ParsedFeed>> parsed = new ArrayList<>();
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            String counter = (i + 1) + "/" + zipFiles.length;
            Step<ParsedFeed> parse = new Step<>(() -> read(zipFile, counter, cache, todayEpochDay));
            parsed.add(parse);
            feedParser.execute(parse);
        }
        return parsed;
    }

    /** The feed of the zip, parsed or kept from an earlier load; counter is "i/n" for the log. */
    private ParsedFeed read(File zipFile, String counter, ParsedFeedCache.Load cache, int todayEpochDay)
            throws IOException {
        String source = FeedFiles.source(zipFile.getName());
        return cache.feed(zipFile, source, () -> {
            log.info("[{}] Loading: {} (source={})", counter, zipFile.getName(), source);
            long startMs = System.currentTimeMillis();
            ParsedFeed feed = reader.read(zipFile, source, todayEpochDay);
            log.info("[{}] Parsed {} in {} ms", counter, zipFile.getName(), System.currentTimeMillis() - startMs);
            return feed;
        });
    }
}
