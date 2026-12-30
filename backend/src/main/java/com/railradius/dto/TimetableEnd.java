package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/** Whether a station's timetable has run out; returned by {@code GET /api/stations/{id}/timetable-end} (#401). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TimetableEnd {

    /** The last day of the station's trains, or of its country's; null while a train still leaves the station. */
    private LocalDate lastDay;
    /** The station's country (ISO code) if the timetables of the whole country have run out, else null. */
    private String country;
}
