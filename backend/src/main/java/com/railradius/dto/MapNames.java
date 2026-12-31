package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Where the page finds the files of station names by area, returned by {@code GET /tiles/names/files.json}. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MapNames {

    // The folder of the current version's files, e.g. /tiles/names/0123456789abcdef/
    private String names;
}
