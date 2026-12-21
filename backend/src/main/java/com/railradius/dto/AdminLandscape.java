package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** The rail network of Europe with its trains per day, for the admin panel's landscape (#349). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AdminLandscape {
    private List<StationPeak> stations;
    private List<TrackStretch> stretches;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StationPeak {
        private String id;
        private String name;
        private double latitude;
        private double longitude;
        private double trainsPerDay;
    }

    /** Track between two neighbouring stations, the trains of both directions together. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TrackStretch {
        private double trainsPerDay;
        /** False for a straight line where no track route was found. */
        private boolean onTrack;
        /** [lon, lat] each. */
        private float[][] points;
    }
}
