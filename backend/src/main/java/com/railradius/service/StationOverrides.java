package com.railradius.service;

import com.railradius.util.ResourceLines;
import com.railradius.util.StopIds;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Hand-curated fixes for stops whose feed data is clearly wrong, from {@code station-overrides.txt} (#115): the only
 * place a wrong stop is corrected. Keyed by source and the raw stop ID of stops.txt.
 */
final class StationOverrides {

    private static final String OVERRIDES_RESOURCE = "/station-overrides.txt";
    // source, raw stop ID and action: what every line has
    private static final int MIN_FIELDS = 3;

    /**
     * CHECKED changes nothing: a person checked the stop and found it right, so the sanity rules leave it alone.
     * MERGE folds the stop into another station, which keeps its name and position. ENGLISH replaces a wrong English
     * name of the feed's translations ({@link StopNameTranslations}). CLOCK replaces a wrong time zone, with which the
     * feed also worked out the stop's times.
     */
    enum Action {
        MOVE(5), HIDE(3), CHECKED(3), MERGE(4), ENGLISH(4), CLOCK(4);

        private final int fields;

        Action(int fields) {
            this.fields = fields;
        }
    }

    /**
     * lat and lon are set for {@link Action#MOVE} only, mergeInto (a canonical stop ID) for {@link Action#MERGE},
     * english for {@link Action#ENGLISH}, timeZone for {@link Action#CLOCK}; group is the {@code ## } heading above the
     * line, null above the first one.
     */
    record Fix(String source, String rawStopId, Action action, double lat, double lon, String mergeInto,
                    String english, String timeZone, String group) {}

    private final Map<String, Fix> bySourceAndStop = new HashMap<>();

    StationOverrides() {
        for (ResourceLines.HeadedLine line : ResourceLines.readUnderHeadings(OVERRIDES_RESOURCE)) {
            Fix fix = parse(line.line(), line.heading());
            if (bySourceAndStop.put(StopIds.of(fix.source(), fix.rawStopId()), fix) != null) {
                throw new IllegalStateException("Station override listed twice: " + line.line());
            }
        }
    }

    Collection<Fix> all() {
        return bySourceAndStop.values();
    }

    Optional<Fix> of(String source, String rawStopId) {
        return Optional.ofNullable(bySourceAndStop.get(StopIds.of(source, rawStopId)));
    }

    // Format: source;raw stop ID; then move;lat;lon or hide or checked or merge;canonical stop ID or english;name or
    // clock;zone
    private static Fix parse(String line, String group) {
        List<String> fields = ResourceLines.fields(line);
        Action action = fields.size() < MIN_FIELDS ? null : Arrays.stream(Action.values())
                .filter(known -> known.name().toLowerCase(Locale.ROOT).equals(fields.get(2))
                        && known.fields == fields.size())
                .findFirst().orElse(null);
        if (action == null) throw new IllegalStateException("Invalid station override: " + line);
        boolean move = action == Action.MOVE;
        return new Fix(fields.get(0), fields.get(1), action,
                move ? Double.parseDouble(fields.get(3)) : Double.NaN,
                move ? Double.parseDouble(fields.get(4)) : Double.NaN,
                action == Action.MERGE ? fields.get(3) : null,
                action == Action.ENGLISH ? fields.get(3) : null,
                action == Action.CLOCK ? fields.get(3) : null, group);
    }
}
