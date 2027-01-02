package com.railradius.service;

/**
 * The days of all trips of one train number, and how many they are when each trip's are counted for itself: as many
 * if never two of them run on one day.
 */
record TrainDays(ServiceDays days, long tripDays) {

    static TrainDays of(ServiceDays days) {
        return new TrainDays(days, days.dayCount());
    }

    TrainDays and(TrainDays other) {
        return new TrainDays(days.union(other.days), tripDays + other.tripDays);
    }

    /** Whether the number names one train, not a line with several a day. */
    boolean isOneTrain() {
        return days != ServiceDays.EVERY_DAY && days.dayCount() == tripDays;
    }

    /** Whether the number names one train that runs often enough. */
    boolean isRegularTrain(int minRunningDays) {
        return isOneTrain() && RareTrainFilter.runsOftenEnough(days, minRunningDays);
    }
}
