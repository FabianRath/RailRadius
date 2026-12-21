package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AdminNetworkGraph {
    private List<StationNode> stations;
    private List<ConnectionEdge> connections;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StationNode {
        private String id;
        private String name;
        /** ISO code of the station's country; null when unknown. */
        private String country;
        private Double latitude;
        private Double longitude;
        /** PROTOTYPE: trains leaving or ending here on an average day of the timetable. */
        private double trainsPerDay;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConnectionEdge {
        private int from;
        private int to;
        /** PROTOTYPE: trains between the two on an average day, both directions together. */
        private double trainsPerDay;
    }
}
