package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** That what a kept feed holds as JSON loses no field, also one no test feed sets. */
class ParsedFeedFileTest {

    // Every value another one, so that two fields can't be taken for each other
    private int made;

    @Test
    void everyFieldOfEveryTypeSurvivesTheFile(@TempDir Path dir) throws Exception {
        Station station = filled(Station.class);
        // Set after the parse and left out of the file; a parse that set it would lose it
        station.setRegion(null);
        ParsedFeed feed = new ParsedFeed(List.of(filled(AppliedStationOverride.class)),
                Optional.of(filled(FeedTimespan.class)), 5,
                new FeedTrips(List.of(station), new TripColumns(), new StationEdges(),
                        List.of(filled(SeatTransfers.Pair.class))),
                List.of(filled(RemovedStation.class)), Map.of("a:1", Set.of("Name")), Map.of("a:1", 7),
                filled(ParsedFeed.BuildDays.class));
        ParsedFeedFile.Entry entry = new ParsedFeedFile.Entry(feed, Instant.ofEpochSecond(7),
                List.of(filled(FeedWarnings.Warning.class)));
        Path file = dir.resolve("feed");

        ParsedFeedFile.write(file, new byte[32], entry);
        ParsedFeedFile.Entry read = ParsedFeedFile.read(file, new byte[32]).orElseThrow();

        assertThat(read.parsedAt()).isEqualTo(entry.parsedAt());
        assertThat(read.warnings()).isEqualTo(entry.warnings());
        assertThat(read.feed()).usingRecursiveComparison().ignoringFields("trips.columns", "trips.edges")
                .isEqualTo(feed);
    }

    private <T> T filled(Class<T> type) throws ReflectiveOperationException {
        return type.cast(value(type));
    }

    /** A value that is no default of any kind: of a record or a data class with every field set. */
    private Object value(Type type) throws ReflectiveOperationException {
        made++;
        if (type == String.class) return "text " + made;
        if (type == int.class || type == Integer.class) return made;
        if (type == double.class || type == Double.class) return made + 0.5;
        if (type == boolean.class || type == Boolean.class) return true;
        if (type == LocalDate.class) return LocalDate.ofEpochDay(20_000 + made);
        if (type instanceof ParameterizedType list && list.getRawType() == List.class) {
            return List.of(value(list.getActualTypeArguments()[0]));
        }
        Class<?> raw = (Class<?>) type;
        if (raw.isRecord()) return record(raw);
        assertThat(raw.getPackageName()).as("teach this test to fill a " + raw).startsWith("com.railradius.");
        Constructor<?> constructor = raw.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object object = constructor.newInstance();
        for (Field field : raw.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            field.set(object, value(field.getGenericType()));
        }
        return object;
    }

    private Object record(Class<?> type) throws ReflectiveOperationException {
        List<Class<?>> types = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (RecordComponent component : type.getRecordComponents()) {
            types.add(component.getType());
            values.add(value(component.getGenericType()));
        }
        Constructor<?> constructor = type.getDeclaredConstructor(types.toArray(Class<?>[]::new));
        constructor.setAccessible(true);
        return constructor.newInstance(values.toArray());
    }
}
