package com.railradius.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/** The directory of the GTFS zips: the update centre downloads into it, the data service loads from it. */
@Component
public class GtfsDirectory {

    private final Path path;

    GtfsDirectory(@Value("${railradius.gtfs.directory:./data/gtfs}") String directory) {
        this.path = Path.of(directory).toAbsolutePath();
    }

    Path path() {
        return path;
    }
}
