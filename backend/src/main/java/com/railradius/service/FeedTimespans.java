package com.railradius.service;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipFile;

/** Works out a feed's {@link FeedTimespan}. */
final class FeedTimespans {

    private FeedTimespans() {
    }

    /** Empty if no service of the feed runs on any day. */
    static Optional<FeedTimespan> read(ZipFile zipFile, String source) throws IOException {
        Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
        if (FeedValidity.of(calendar).isEmpty()) return Optional.empty();
        return of(source, calendar, RailServices.read(zipFile, source));
    }

    /** Like {@link #read}, with the trains already counted. */
    static Optional<FeedTimespan> of(String source, Map<String, ServiceDays> calendar, RailServices services) {
        return FeedValidity.of(calendar).map(validity -> new FeedTimespan(source, validity,
                EarlyEndingOperators.of(services, calendar, validity.lastDay()),
                services.trainsPerDay(calendar, validity)));
    }
}
