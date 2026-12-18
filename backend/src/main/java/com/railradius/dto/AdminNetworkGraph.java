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
    private int stationsWithoutCoordinates;
    private int connectionsWithoutCoordinates;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StationNode {
        private String id;
        private String name;
        private double latitude;
        private double longitude;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConnectionEdge {
        private int from;
        private int to;
    }
}
