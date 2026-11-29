package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** The days a journey runs on, as data the page words in its own language (#185). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RunningDays {
    // ISO weekdays (1 = Monday), ascending, on which it runs regularly; empty if the days follow no weekday pattern
    private List<Integer> weekdays;
    // How many days of the timetable it runs on
    private int dayCount;
    // The next days it runs from today on, as ISO dates (2026-12-04), ascending; at most a few of dayCount
    private List<String> dates;
    // The last day it runs, as an ISO date, so a train's dates can be shown as a range (#186)
    private String lastDate;
}
