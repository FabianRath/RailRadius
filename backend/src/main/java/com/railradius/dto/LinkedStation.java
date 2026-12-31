package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.railradius.model.Station;

import java.util.List;

/**
 * The answer of {@code GET /api/stations/{id}}: the station, and for a city that is one start (#423) its stations, the
 * main one first; for a station they are left out.
 */
public record LinkedStation(@JsonUnwrapped Station station,
                            @JsonInclude(JsonInclude.Include.NON_NULL) List<CityStation> cityStations) {
}
