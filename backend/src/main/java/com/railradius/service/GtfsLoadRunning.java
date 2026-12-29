package com.railradius.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A load from the zips was asked for while another (#20) or a feed download runs; it is turned away. */
public class GtfsLoadRunning extends ResponseStatusException {

    GtfsLoadRunning() {
        this("A GTFS reload is already running");
    }

    GtfsLoadRunning(String reason) {
        super(HttpStatus.CONFLICT, reason);
    }
}
