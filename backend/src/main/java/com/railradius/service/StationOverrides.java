package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Hand-curated fixes for stops whose feed data is clearly wrong, from {@code station-overrides.txt} (#115): the only
 * place a wrong stop is corrected. Keyed by source and the raw stop ID of stops.txt.
 */
final class StationOverrides {

    private static final String OVERRIDES_RESOURCE = "/station-overrides.txt";
    // hide and checked
    private static final int ACTION_ONLY_FIELDS = 3;
    private static final int MERGE_FIELDS = 4;
    private static final int ENGLISH_FIELDS = 4;
    private static final int MOVE_FIELDS = 5;

    /**
     * CHECKED changes nothing: a person checked the stop and found it right, so the sanity rules leave it alone.
     * MERGE folds the stop into another station, which keeps its name and position. ENGLISH replaces a wrong English
     * name of the feed's translations ({@link StopNameTranslations}).
     */
    enum Action { MOVE, HIDE, CHECKED, MERGE, ENGLISH }

    /**
     * lat and lon are set for {@link Action#MOVE} only, mergeInto (a canonical stop ID) for {@link Action#MERGE},
     * english for {@link Action#ENGLISH}; group is the {@code ## } heading above the line, null above the first one.
     */
    record Override(String source, String rawStopId, Action action, double lat, double lon, String mergeInto,
                    String english, String group) {}

    private final Map<String, Override> bySourceAndStop = new HashMap<>();

    StationOverrides() {
        for (ResourceLines.HeadedLine line : ResourceLines.readUnderHeadings(OVERRIDES_RESOURCE)) {
            Override override = parse(line.line(), line.heading());
            if (bySourceAndStop.put(key(override.source(), override.rawStopId()), override) != null) {
                throw new IllegalStateException("Station override listed twice: " + line.line());
            }
        }
    }

    Collection<Override> all() {
        return bySourceAndStop.values();
    }

    Optional<Override> of(String source, String rawStopId) {
        return Optional.ofNullable(bySourceAndStop.get(key(source, rawStopId)));
    }

    private static String key(String source, String rawStopId) {
        return source + ":" + rawStopId;
    }

    // Format: source;raw stop ID; then move;lat;lon or hide or checked or merge;canonical stop ID or english;name
    private static Override parse(String line, String group) {
        List<String> fields = ResourceLines.fields(line);
        if (fields.size() < ACTION_ONLY_FIELDS) throw new IllegalStateException("Invalid station override: " + line);
        String source = fields.get(0);
        String rawStopId = fields.get(1);
        String action = fields.get(2);
        if (action.equals("hide") && fields.size() == ACTION_ONLY_FIELDS) {
            return new Override(source, rawStopId, Action.HIDE, Double.NaN, Double.NaN, null, null, group);
        }
        if (action.equals("checked") && fields.size() == ACTION_ONLY_FIELDS) {
            return new Override(source, rawStopId, Action.CHECKED, Double.NaN, Double.NaN, null, null, group);
        }
        if (action.equals("merge") && fields.size() == MERGE_FIELDS) {
            return new Override(source, rawStopId, Action.MERGE, Double.NaN, Double.NaN, fields.get(3),
                    null, group);
        }
        if (action.equals("english") && fields.size() == ENGLISH_FIELDS) {
            return new Override(source, rawStopId, Action.ENGLISH, Double.NaN, Double.NaN, null, fields.get(3),
                    group);
        }
        if (action.equals("move") && fields.size() == MOVE_FIELDS) {
            return new Override(source, rawStopId, Action.MOVE,
                    Double.parseDouble(fields.get(3)), Double.parseDouble(fields.get(4)), null, null,
                    group);
        }
        throw new IllegalStateException("Invalid station override: " + line);
    }
}
