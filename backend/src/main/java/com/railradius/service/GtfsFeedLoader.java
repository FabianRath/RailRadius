package com.railradius.service;

import com.railradius.util.FeedFiles;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;

/** Parses the rail part of every {@code gtfs_<source>.zip} in a directory into a {@link RailNetwork}. */
@Component
@Slf4j
public class GtfsFeedLoader {

    private final Executor feedParser;
    private final GtfsStopLoader stopLoader = new GtfsStopLoader();
    private final FeedReader reader = new FeedReader(stopLoader, new GtfsTripLoader());

    GtfsFeedLoader(@Qualifier("gtfsParseExecutor") Executor feedParser) {
        this.feedParser = feedParser;
    }

    /** False if the directory is missing or has no zip, as in a fresh checkout. */
    boolean hasFeeds(String directory) {
        return !FeedFiles.zips(Path.of(directory)).isEmpty();
    }

    /**
     * Returns the zips read, in the order they were read. todayEpochDay decides which feeds have expired and run on
     * a rolling calendar ({@link RollingCalendar}).
     */
    List<Path> loadDirectory(String directory, RailNetwork network, GtfsLoadProgress progress, int todayEpochDay) {
        File dir = new File(directory);
        if (!dir.isDirectory()) throw new IllegalStateException("GTFS directory not found: " + directory);
        List<Path> zips = FeedFiles.zips(dir.toPath());
        File[] zipFiles = zips.stream().map(Path::toFile).toArray(File[]::new);
        if (zipFiles.length == 0) throw new IllegalStateException("No .zip files found in: " + directory);
        log.info("Found {} GTFS file(s):", zipFiles.length);
        for (File f : zipFiles) log.info("  - {}", f.getName());
        progress.feedsFound(zipFiles);

        List<Step<ParsedFeed>> parsed = parseAll(zipFiles, todayEpochDay);
        // In file-name order, as each feed was once read straight into the network: same calls, same result (#137)
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            progress.feedStarted(zipFile);
            try {
                if (parsed.get(i).join().applyTo(network) == 0) {
                    log.warn("{} added no rail connections to the graph; see the messages above", zipFile.getName());
                }
            } catch (Exception e) {
                throwErrorBehind(e);
                log.error("Failed to load {}", zipFile.getName(), e);
            }
            parsed.set(i, null);
            progress.feedFinished(zipFile);
        }
        stopLoader.reportUnusedOverrides(
                network, Arrays.stream(zipFiles).map(f -> FeedFiles.source(f.getName())).toList());
        return zips;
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

    /** Starts parsing every zip on the parse threads; the steps are in the order of the zips. */
    private List<Step<ParsedFeed>> parseAll(File[] zipFiles, int todayEpochDay) {
        List<Step<ParsedFeed>> parsed = new ArrayList<>();
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            String counter = (i + 1) + "/" + zipFiles.length;
            Step<ParsedFeed> parse = new Step<>(() -> parseFeed(zipFile, counter, todayEpochDay));
            parsed.add(parse);
            feedParser.execute(parse);
        }
        return parsed;
    }

    /** Reads the feed from its zip without touching the network; counter is "i/n" for the log. */
    private ParsedFeed parseFeed(File zipFile, String counter, int todayEpochDay) {
        String source = FeedFiles.source(zipFile.getName());
        log.info("[{}] Loading: {} (source={})", counter, zipFile.getName(), source);
        long startMs = System.currentTimeMillis();
        try {
            ParsedFeed feed = reader.read(zipFile, source, todayEpochDay);
            log.info("[{}] Parsed {} in {} ms", counter, zipFile.getName(), System.currentTimeMillis() - startMs);
            return feed;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
