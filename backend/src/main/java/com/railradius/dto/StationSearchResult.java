package com.railradius.dto;

/** A station as {@code GET /api/stations/search} finds it; connections are the trips that stop there. */
public record StationSearchResult(String id, String name, Double latitude, Double longitude, String country,
                                  int connections) {
}
