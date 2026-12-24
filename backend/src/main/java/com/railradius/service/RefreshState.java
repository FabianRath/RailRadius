package com.railradius.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What the data refresh remembers of each feed between its runs, in {@code state.json} of its directory. */
record RefreshState(Map<String, Feed> feeds) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param urlKey       which URL the validators are of: a hash, as the URL may hold a key
     * @param problem      why the newest version is not in use, null if it is
     * @param problemSince the day of the first of the checks in a row that found a problem
     * @param held         whether the refused version is kept, so it can be accepted by hand
     * @param changes      the versions taken over since the served store
     */
    record Feed(String urlKey, FeedDownloader.Validators validators, String problem, LocalDate problemSince,
                boolean held, List<Change> changes) {

        static final Feed NEW = new Feed(null, FeedDownloader.Validators.NONE, null, null, false, List.of());

        Feed withoutChangesUntil(LocalDate day) {
            return new Feed(urlKey, validators, problem, problemSince, held,
                    changes.stream().filter(change -> change.day().isAfter(day)).toList());
        }
    }

    /** {@code comparison} is null for a feed's first version. */
    record Change(LocalDate day, String source, boolean forced, List<String> notes, FeedComparison comparison) {}

    static RefreshState read(Path file) throws IOException {
        if (!Files.exists(file)) return new RefreshState(new TreeMap<>());
        return JsonFiles.read(JSON, file, RefreshState.class);
    }

    void write(Path file) throws IOException {
        try {
            JsonFiles.write(JSON.writerWithDefaultPrettyPrinter(), this, file);
        } catch (JacksonException e) {
            throw new IOException("Could not write " + file, e);
        }
    }

    Feed feed(String source) {
        return feeds.getOrDefault(source, Feed.NEW);
    }
}
