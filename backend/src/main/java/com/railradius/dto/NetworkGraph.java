package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** The stations of the served graph and the links between them, from {@code GET /api/graph} (#466). */
@Data
@AllArgsConstructor
public class NetworkGraph {
    private List<Station> stations;
    /** Pairs of positions in {@code stations}, one after the other: {@code a, b, a, b, …}. */
    private int[] links;

    /** As {@code [id, name, country]}, which keeps the names of the fields out of an answer for every station. */
    @Data
    @AllArgsConstructor
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    public static class Station {
        private String id;
        private String name;
        /** ISO code of the station's country; null when unknown. */
        private String country;
    }
}
