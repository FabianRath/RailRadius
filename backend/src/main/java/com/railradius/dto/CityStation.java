package com.railradius.dto;

/** One of the stations a search from a whole city starts at (#423). */
public record CityStation(String id, String name, Double latitude, Double longitude, String country) {
}
