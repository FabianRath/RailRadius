package com.railradius.service;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What the data refresh remembers of each feed between its runs, in {@code state.json} of its directory. */
record RefreshState(Map<String, Feed> feeds) {

    // A number that a newer version has added is missing in the file of the one before
    private static final ObjectMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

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

        Feed withoutProblem() {
            return new Feed(urlKey, validators, null, null, false, changes);
        }

        /** {@code problemSince} stays the first day in a row that had one. */
        Feed withProblem(String newProblem, boolean isHeld, LocalDate today) {
            LocalDate since = problemSince == null ? today : problemSince;
            return new Feed(urlKey, validators, newProblem, since, isHeld, changes);
        }

        Feed withoutChangesUntil(Instant time) {
            return new Feed(urlKey, validators, problem, problemSince, held,
                    changes.stream().filter(change -> change.takenOver().isAfter(time)).toList());
        }
    }

    /** {@code comparison} is null for a feed's first version. */
    record Change(Instant takenOver, String source, boolean forced, List<String> notes, FeedComparison comparison) {}

    /** Empty without a file or with one that can't be read: then each feed is downloaded and judged once more. */
    static RefreshState read(Path file) {
        if (Files.exists(file)) {
            try {
                return JsonFiles.read(JSON, file, RefreshState.class);
            } catch (IOException e) {
                JsonFiles.moveAside(file, e);
            }
        }
        return new RefreshState(new TreeMap<>());
    }

    void write(Path file) throws IOException {
        JsonFiles.write(JSON.writerWithDefaultPrettyPrinter(), this, file);
    }

    Feed feed(String source) {
        return feeds.getOrDefault(source, Feed.NEW);
    }
}
