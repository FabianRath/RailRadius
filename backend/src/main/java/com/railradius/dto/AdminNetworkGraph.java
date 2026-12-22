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
