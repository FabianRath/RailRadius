package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A station the map names (#96), ranked by importance (its edges), and what the stream leaves out of a found station
 * ({@link FoundStations}): from {@code GET /api/station-labels} (#108).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class StationLabel {
    private String id;
    private String name;
    private String country;
    private double latitude;
    private double longitude;
    private int importance;
}
