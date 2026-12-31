package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/** Where each station of a {@link NetworkGraph} lies in the picture of the whole network (#488). */
@Data
@AllArgsConstructor
public class NetworkLayout {
    /** The version of the {@code /api/graph} answer the positions belong to, as the timetables can be reloaded. */
    private String graph;
    /** A pair per station, in that answer's order: {@code x, y, x, y, …}. */
    private int[] positions;
}
