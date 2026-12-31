package com.railradius.service;

import com.railradius.model.Station;

import java.util.List;

/**
 * A city that is one start (#423): a search from it begins at all its stations at once.
 *
 * @param place    the city as a start is described: its ID and name, for the rest its main station's
 * @param stations at least two, the main one first
 */
record City(Station place, List<Station> stations) {

    /** What a city's ID begins with; a station's begins with its feed's name. */
    static final String ID_PREFIX = "city:";

    String id() {
        return place.getId();
    }
}
