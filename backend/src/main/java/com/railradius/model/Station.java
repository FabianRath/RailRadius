package com.railradius.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.With;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Station {
    private String id;
    @With
    private String name;
    private Double latitude;
    private Double longitude;
    private String parentStation;
    // ISO 3166-1 alpha-2 code from the coordinates; null at sea or outside the covered countries
    private String country;
    // IANA zone its clocks show (stop_timezone, else the feed's agency_timezone); null: the reference zone (#242)
    private String timeZone;
    // The region of its network, from NetworkRegions; not in the API: the browser data says which region it serves
    @JsonIgnore
    private String region;
}
