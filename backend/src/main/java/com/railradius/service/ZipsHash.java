package com.railradius.service;

import com.railradius.util.ContentVersion;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

/**
 * The SHA-256 ({@code ContentVersion.sha256}) of the zips a store is built from, read on a thread of its own
 * while the zips are
 * parsed: reading gigabytes takes from seconds to minutes, by what the disk cache holds.
 */
@Slf4j
final class ZipsHash {

    /** What changes when a zip is replaced; fileKey is null on Windows. */
    private record ZipState(Path zip, long sizeBytes, FileTime modified, FileTime created, Object fileKey) {}

    private record EarlyHash(List<ZipState> states, byte[] hash) {}

    private final Step<EarlyHash> early;

    private ZipsHash(Step<EarlyHash> early) {
        this.early = early;
    }

    /** Starts reading the zips, which are in file name order. */
    static ZipsHash start(List<Path> zips) {
        return new ZipsHash(Step.start("gtfs-hash", () ->
                // Before the reading, so a zip that changes meanwhile is noticed
                new EarlyHash(states(zips), ContentVersion.sha256(zips))));
    }

    /**
     * The hash of the zips the store was built from, waiting for it if need be. They are read again if they could not
     * be read, are not the ones hashed so far or have changed since.
     */
    byte[] of(List<Path> zips) throws IOException {
        try {
            EarlyHash read = early.join();
            if (read.states().equals(states(zips))) return read.hash();
            log.warn("The zips changed while they were loaded: hashed again");
        } catch (RuntimeException | Error e) {
            log.warn("The zips could not be hashed while they were loaded: hashed again", e);
        }
        return ContentVersion.sha256(zips);
    }

    private static List<ZipState> states(List<Path> zips) throws IOException {
        List<ZipState> states = new ArrayList<>();
        for (Path zip : zips) {
            BasicFileAttributes attributes = Files.readAttributes(zip, BasicFileAttributes.class);
            states.add(new ZipState(zip, attributes.size(), attributes.lastModifiedTime(),
                    attributes.creationTime(), attributes.fileKey()));
        }
        return states;
    }
}
