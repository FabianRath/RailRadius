package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** The landscape's files (#464): the heights in cells for the first view and in full detail, and the stations. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LandscapeInfo {
    private LandscapeFileInfo coarse;
    private LandscapeFileInfo full;
    private LandscapeFileInfo stations;
}
