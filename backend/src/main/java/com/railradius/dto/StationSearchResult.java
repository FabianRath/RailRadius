package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * A station as {@code GET /api/stations/search} finds it; connections are the trips that stop there. A city that is one
 * start (#423) has its stations too, the main one first, and the trips of each; for a station they are left out.
 */
public record StationSearchResult(String id, String name, Double latitude, Double longitude, String country,
                                  int connections,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) List<CityStation> cityStations) {
}
