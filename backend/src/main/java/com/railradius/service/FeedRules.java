package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;

import java.io.IOException;
import java.util.Map;
import java.util.zip.ZipFile;

/** The per-feed rule files of the trips, read once. */
record FeedRules(TrainCategories categories, FeedQualities qualities, RouteTypes routeTypes,
                 TwoLanguageNames twoLanguageNames, PlaceholderTrips placeholders, NotRailRules notRail,
                 TrainNumberFeeds numberFeeds, ThroughPlaces throughPlaces) {

    static final FeedRules APP = new FeedRules(new TrainCategories(), new FeedQualities(), new RouteTypes(),
            new TwoLanguageNames(), new PlaceholderTrips(), new NotRailRules(), new TrainNumberFeeds(),
            new ThroughPlaces());

    /** As {@link RailTripReader#loadRailRoutes}. */
    Map<String, RailRoute> railRoutes(ZipFile zipFile, String source) throws IOException {
        return RailTripReader.loadRailRoutes(zipFile, source, categories, routeTypes, twoLanguageNames);
    }

    /** As {@link RailServices.Counter#of}. */
    RailServices.Counter counter(Map<String, RailRoute> routes, String source, TripFrequencies frequencies) {
        return RailServices.Counter.of(routes, source, notRail, placeholders, frequencies);
    }
}
