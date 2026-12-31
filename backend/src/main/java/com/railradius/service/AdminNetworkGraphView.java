package com.railradius.service;

import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.AdminNetworkGraph.ConnectionEdge;
import com.railradius.dto.AdminNetworkGraph.StationNode;
import com.railradius.dto.NetworkGraph;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.stream.IntStream;

@Service
@RequiredArgsConstructor
public class AdminNetworkGraphView {

    private final TransitGraph transitGraph;

    public AdminNetworkGraph get() {
        NetworkGraph graph = NetworkGraphs.of(transitGraph.served());
        int[] links = graph.getLinks();
        return AdminNetworkGraph.builder()
                .stations(graph.getStations().stream()
                        .map(station -> new StationNode(station.getId(), station.getName(), station.getCountry()))
                        .toList())
                .connections(IntStream.range(0, links.length / 2)
                        .mapToObj(link -> new ConnectionEdge(links[2 * link], links[2 * link + 1]))
                        .toList())
                .build();
    }
}
