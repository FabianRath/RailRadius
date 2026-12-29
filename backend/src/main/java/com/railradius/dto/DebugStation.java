package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A station as the admin's debug overlay draws it, coloured by its edges. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DebugStation {
    private String id;
    private String name;
    private double lat;
    private double lon;
    private int edges;
}
