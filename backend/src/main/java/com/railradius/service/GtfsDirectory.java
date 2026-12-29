package com.railradius.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The directory of the GTFS zips: the update centre downloads into it, the data service loads from it. Only one of the
 * two works on the zips at a time, as a load reads those that a download replaces.
 */
@Component
public class GtfsDirectory {

    private final Path path;
    private final ReentrantLock zipsInUse = new ReentrantLock();

    GtfsDirectory(@Value("${railradius.gtfs.directory:./data/gtfs}") String directory) {
        this.path = Path.of(directory).toAbsolutePath();
    }

    Path path() {
        return path;
    }

    /** Held by a download while it replaces zips, and by a load while it reads them. */
    Lock zipsInUse() {
        return zipsInUse;
    }
}
