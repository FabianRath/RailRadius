package com.railradius.service;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * The search in Rust (#273), called through the FFM API ({@code java.lang.foreign}): the native library that
 * {@code scripts/engine.sh build} makes of {@code engine/}, whose interface is {@code engine/src/native.rs}. A
 * {@link Timetable} holds the trips of a {@link TimetableStore} that a mode's searches ride over a horizon from a day
 * on, in native memory, a {@link Search} is one search on it.
 * Every call throws an {@link IllegalStateException} with the engine's message if the engine fails, a panic in it
 * included.
 */
final class NativeEngine {

    /** What {@link Search#nextRound} answers when no round was left. */
    static final int NO_ROUND = -1;
    /** What {@link Search#nextRound} answers when the search ran past its deadline. */
    static final int STOPPED = -2;
    /** The start index of a start the store doesn't know. */
    static final int NO_START = -1;
    /** Values per path of {@link Search#roundPaths}. */
    static final int VALUES_PER_ROUND_PATH = 7;

    private static final String LIBRARY_NAME = "railradius_engine";
    private static final int FAILED = -3;

    // railradius_result_column's columns, in CompactResult.Labels order, then per station its path's last label and how
    // often it is reached like that (Frequency.ofPacked)
    private static final int COLUMN_TRIP = 0;
    private static final int COLUMN_PREVIOUS = 1;
    private static final int COLUMN_DURATION_MINUTES = 2;
    private static final int COLUMN_BOARD_INDEX = 3;
    private static final int COLUMN_ALIGHT_INDEX = 4;
    private static final int COLUMN_TRANSFERS = 5;
    private static final int COLUMN_LABEL_OF = 6;
    private static final int COLUMN_FREQUENCY = 7;

    private final MethodHandle storeColumns;
    private final MethodHandle timetableBuild;
    private final MethodHandle timetableFree;
    private final MethodHandle searchStart;
    private final MethodHandle searchNextRound;
    private final MethodHandle searchRoundPaths;
    private final MethodHandle searchResult;
    private final MethodHandle resultColumn;
    private final MethodHandle searchClose;
    private final MethodHandle error;
    private final MethodHandle packFile;
    private final MethodHandle unpackFile;
    private final MethodHandle packPackedFile;
    private final MethodHandle unpackPackedFile;
    private final MethodHandle updateFile;
    private final MethodHandle applyUpdateFile;

    private NativeEngine(SymbolLookup library) {
        Linker linker = Linker.nativeLinker();
        // Copying the columns only reads them, so it may read the heap arrays while the GC waits
        this.storeColumns = linker.downcallHandle(symbol(library, "railradius_store_columns"),
                FunctionDescriptor.of(ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG,
                        ADDRESS, ADDRESS, JAVA_LONG,
                        ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG,
                        ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG,
                        ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG),
                Linker.Option.critical(true));
        this.timetableBuild = handle(linker, library, "railradius_timetable_build",
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT));
        this.timetableFree = handle(linker, library, "railradius_timetable_free", FunctionDescriptor.ofVoid(ADDRESS));
        this.searchStart = handle(linker, library, "railradius_search_start",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG,
                        JAVA_INT));
        this.searchNextRound = handle(linker, library, "railradius_search_next_round",
                FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        this.searchRoundPaths = handle(linker, library, "railradius_search_round_paths",
                FunctionDescriptor.of(ADDRESS, ADDRESS));
        this.searchResult = handle(linker, library, "railradius_search_result",
                FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        this.resultColumn = handle(linker, library, "railradius_result_column",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS));
        this.searchClose = handle(linker, library, "railradius_search_close", FunctionDescriptor.ofVoid(ADDRESS));
        this.error = handle(linker, library, "railradius_error", FunctionDescriptor.of(ADDRESS, ADDRESS));
        FunctionDescriptor files = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG);
        this.packFile = handle(linker, library, "railradius_pack_file", files);
        this.unpackFile = handle(linker, library, "railradius_unpack_file", files);
        this.packPackedFile = handle(linker, library, "railradius_pack_packed_file", files);
        this.unpackPackedFile = handle(linker, library, "railradius_unpack_packed_file", files);
        this.updateFile = handle(linker, library, "railradius_update_file",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG));
        this.applyUpdateFile = handle(linker, library, "railradius_apply_update_file",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG));
    }

    /**
     * The engine in the directory, which holds the library as the platform names it.
     *
     * @throws IllegalStateException without the library there
     */
    static NativeEngine required(String directory) {
        Path library = Path.of(directory, System.mapLibraryName(LIBRARY_NAME)).toAbsolutePath();
        if (!Files.isRegularFile(library)) {
            throw new IllegalStateException("No search engine library in " + library.getParent()
                    + ": build it with scripts/engine.sh build, or set railradius.search.engine-dir");
        }
        return new NativeEngine(SymbolLookup.libraryLookup(library, Arena.global()));
    }

    /**
     * Writes the quick file of a {@link BrowserDataFile} to packed (engine/src/quick/): what a browser loads. The
     * engine reads and writes the files itself, outside the heap.
     */
    void pack(Path file, Path packed) {
        convert(packFile, file, packed);
    }

    /** The {@link BrowserDataFile} of a quick file, as a browser unpacks it; the tests read it back. */
    void unpack(Path packed, Path file) {
        convert(unpackFile, packed, file);
    }

    /**
     * Writes the packed file of a {@link BrowserDataFile} (engine/src/packed/): half the quick file's size, but slow to
     * make and to unpack. It packs on the calling thread.
     */
    void packSmall(Path file, Path packed) {
        convert(packPackedFile, file, packed);
    }

    /** The {@link BrowserDataFile} of a packed file, as a browser unpacks it; the tests read it back. */
    void unpackSmall(Path packed, Path file) {
        convert(unpackPackedFile, packed, file);
    }

    /**
     * Writes the update (engine/src/packed/update.rs) that makes of an older {@link BrowserDataFile} the newer one,
     * built for today (an epoch day), and checks it by applying it. It works on the calling thread.
     */
    void update(Path older, Path newer, int today, Path update) {
        try (Arena arena = Arena.ofConfined()) {
            Name olderName = Name.of(arena, older);
            Name newerName = Name.of(arena, newer);
            Name updateName = Name.of(arena, update);
            done((int) invoke(updateFile, olderName.bytes(), olderName.length(), newerName.bytes(),
                    newerName.length(), today, updateName.bytes(), updateName.length()));
        }
    }

    /** The newer file of an older one and an update, as a browser makes it; the tests read it back. */
    void applyUpdate(Path older, Path update, Path newer) {
        try (Arena arena = Arena.ofConfined()) {
            Name olderName = Name.of(arena, older);
            Name updateName = Name.of(arena, update);
            Name newerName = Name.of(arena, newer);
            done((int) invoke(applyUpdateFile, olderName.bytes(), olderName.length(), updateName.bytes(),
                    updateName.length(), newerName.bytes(), newerName.length()));
        }
    }

    /** A file's name in native memory, as the engine takes it. */
    private record Name(MemorySegment bytes, long length) {

        static Name of(Arena arena, Path file) {
            byte[] name = file.toString().getBytes(StandardCharsets.UTF_8);
            return new Name(arena.allocateFrom(ValueLayout.JAVA_BYTE, name), name.length);
        }
    }

    private void done(int answer) {
        if (answer != 0) throw failure();
    }

    private void convert(MethodHandle handle, Path from, Path to) {
        try (Arena arena = Arena.ofConfined()) {
            Name fromName = Name.of(arena, from);
            Name toName = Name.of(arena, to);
            done((int) invoke(handle, fromName.bytes(), fromName.length(), toName.bytes(), toName.length()));
        }
    }

    /**
     * The timetable of the store for searches in the mode and over the horizon, as of today, which can start from the
     * cities ({@link Cities#startIndex}) as from any station. The engine copies the
     * columns it is built from and lets them go. A search on it spreads its large rounds over as many threads as the
     * JVM sees processors.
     */
    Timetable timetable(TimetableStore store, Cities cities, NetworkMode mode, SearchHorizon horizon,
                        int todayEpochDay) {
        TimetableStore.SearchColumns columns = store.searchColumns();
        DayPatterns.Columns patterns = columns.dayPatterns();
        ChangeTimes times = columns.changeTimes();
        FeedEnds ends = columns.feedEnds();
        Cities.Columns starts = cities.columns(store.stations());
        MemorySegment copied = (MemorySegment) invoke(storeColumns, (long) columns.stationCount(),
                heap(columns.tripFirstEvent()), (long) columns.tripFirstEvent().length,
                heap(columns.evStation()), heap(columns.evDepSec()), heap(columns.evArrSec()),
                (long) columns.evStation().length,
                MemorySegment.ofArray(columns.access().noBoarding()),
                MemorySegment.ofArray(columns.access().noAlighting()), (long) columns.access().noBoarding().length,
                heap(columns.tripDayPattern()), MemorySegment.ofArray(columns.tripQuality()),
                MemorySegment.ofArray(columns.regularDeparture()), (long) columns.regularDeparture().length,
                heap(patterns.firstWords()), heap(patterns.wordStart()), (long) patterns.firstWords().length,
                MemorySegment.ofArray(patterns.words()), (long) patterns.words().length,
                heap(patterns.everyDayPatterns()), (long) patterns.everyDayPatterns().length,
                MemorySegment.ofArray(times.stationMinutes()), MemorySegment.ofArray(times.checkInMinutes()),
                MemorySegment.ofArray(times.checkInDepartures()), (long) times.checkInDepartures().length,
                heap(ends.firstTrip()), heap(ends.lastDay()), (long) ends.firstTrip().length,
                heap(starts.cityStart()), (long) starts.cityStart().length, heap(starts.stations()),
                (long) starts.stations().length);
        checked(copied);
        try (Arena arena = Arena.ofConfined()) {
            byte[] modeName = mode.paramValue().getBytes(StandardCharsets.UTF_8);
            byte[] horizonName = horizon.paramValue().getBytes(StandardCharsets.UTF_8);
            return new Timetable(checked((MemorySegment) invoke(timetableBuild, copied,
                    arena.allocateFrom(ValueLayout.JAVA_BYTE, modeName), (long) modeName.length,
                    arena.allocateFrom(ValueLayout.JAVA_BYTE, horizonName), (long) horizonName.length, todayEpochDay,
                    Runtime.getRuntime().availableProcessors())));
        }
    }

    /**
     * Starts a search from the start index ({@link #NO_START} if the store lacks it); it stops once the deadline has
     * passed. Close it when done. keptScratches is how many searches run at once: the engine drops a scratch of
     * another timetable only to stay within that many.
     */
    Search start(Timetable timetable, int startIndex, SearchOptions options, Duration deadline, int keptScratches) {
        return new Search(checked((MemorySegment) invoke(searchStart, timetable.pointer, startIndex,
                options.maxTransfers(), options.minTransferMins(), options.maxTransferMins(),
                options.maxJourneyMins(), deadline.toNanos(), keptScratches)));
    }

    /** A timetable in native memory; searches started on it keep it until they are closed. */
    final class Timetable implements AutoCloseable {

        private final MemorySegment pointer;

        private Timetable(MemorySegment pointer) {
            this.pointer = pointer;
        }

        @Override
        public void close() {
            invoke(timetableFree, pointer);
        }
    }

    /** A search going round by round, used by one thread at a time. */
    final class Search implements AutoCloseable {

        private final MemorySegment pointer;

        private Search(MemorySegment pointer) {
            this.pointer = pointer;
        }

        /** Runs the next round: how many paths it added; {@link #NO_ROUND} if none was left, or {@link #STOPPED}. */
        int nextRound() {
            return (int) checked((long) invoke(searchNextRound, pointer));
        }

        /**
         * The paths the last round added, seven values each: station, transfers, minutes, 1 if one of its trains has
         * estimated days, then the {@link Frequency}'s days, departures and covered days.
         */
        int[] roundPaths(int count) {
            MemorySegment paths = (MemorySegment) invoke(searchRoundPaths, pointer);
            return paths.reinterpret((long) count * VALUES_PER_ROUND_PATH * Integer.BYTES).toArray(JAVA_INT);
        }

        /** The labels and each station's label of the finished search, copied out. */
        Result result() {
            checked((long) invoke(searchResult, pointer));
            CompactResult.Labels labels = new CompactResult.Labels(ints(COLUMN_TRIP), ints(COLUMN_PREVIOUS),
                    ints(COLUMN_DURATION_MINUTES), column(COLUMN_BOARD_INDEX, ValueLayout.JAVA_SHORT).toArray(
                    ValueLayout.JAVA_SHORT), column(COLUMN_ALIGHT_INDEX, ValueLayout.JAVA_SHORT).toArray(
                    ValueLayout.JAVA_SHORT), column(COLUMN_TRANSFERS, ValueLayout.JAVA_BYTE).toArray(
                    ValueLayout.JAVA_BYTE));
            return new Result(labels, ints(COLUMN_LABEL_OF), ints(COLUMN_FREQUENCY));
        }

        @Override
        public void close() {
            invoke(searchClose, pointer);
        }

        private int[] ints(int column) {
            return column(column, JAVA_INT).toArray(JAVA_INT);
        }

        private MemorySegment column(int column, MemoryLayout element) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment length = arena.allocate(JAVA_LONG);
                MemorySegment values = (MemorySegment) invoke(resultColumn, pointer, column, length);
                return values.reinterpret(length.get(JAVA_LONG, 0) * element.byteSize());
            }
        }
    }

    /** What a search found, as {@link CompactResult} is made of. */
    record Result(CompactResult.Labels labels, int[] labelOfStation, int[] frequencyOfStation) {}

    private static MemorySegment heap(int[] values) {
        return MemorySegment.ofArray(values);
    }

    private static MethodHandle handle(Linker linker, SymbolLookup library, String name,
                                       FunctionDescriptor descriptor) {
        return linker.downcallHandle(symbol(library, name), descriptor);
    }

    private static MemorySegment symbol(SymbolLookup library, String name) {
        return library.find(name).orElseThrow(() -> new IllegalStateException("The engine lacks " + name));
    }

    private static Object invoke(MethodHandle handle, Object... arguments) {
        try {
            return handle.invokeWithArguments(arguments);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("Calling the engine failed", e);
        }
    }

    private MemorySegment checked(MemorySegment pointer) {
        if (pointer.equals(MemorySegment.NULL)) throw failure();
        return pointer;
    }

    private long checked(long answer) {
        if (answer == FAILED) throw failure();
        return answer;
    }

    /** The engine's message of the call that failed on this thread. */
    private IllegalStateException failure() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment length = arena.allocate(JAVA_LONG);
            MemorySegment text = (MemorySegment) invoke(error, length);
            byte[] message = text.reinterpret(length.get(JAVA_LONG, 0)).toArray(ValueLayout.JAVA_BYTE);
            return new IllegalStateException("The engine failed: " + new String(message, StandardCharsets.UTF_8));
        }
    }
}
