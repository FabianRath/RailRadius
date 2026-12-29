package com.railradius.controller;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.DebugStation;
import com.railradius.service.AdminLandscapeView;
import com.railradius.service.AdminNetworkGraphView;
import com.railradius.service.DebugStations;
import com.railradius.service.TransitGraph;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** The admin's debug views, under {@code /api/admin/debug}. */
@RestController
@RequestMapping("/api/admin/debug")
@RequiredArgsConstructor
@Slf4j
public class AdminDebugController {

    private final TransitGraph transitGraph;
    private final AdminNetworkGraphView adminNetworkGraphView;
    private final AdminLandscapeView adminLandscapeView;

    private final AtomicBoolean debugShowAllStations = new AtomicBoolean(false);

    /** Makes the browser show every station, coloured by its edges: curl triggers it, the page polls the status. */
    @PostMapping("/trigger")
    public Map<String, Object> triggerDebug() {
        debugShowAllStations.set(true);
        log.info("Debug overlay triggered — frontend will render all stations");
        return Map.of(
                "message", "Debug overlay activated. The browser will pick this up within 2 seconds.",
                "showAllStations", true,
                "stationCount", transitGraph.getAllStations().size());
    }

    @DeleteMapping("/trigger")
    public Map<String, String> clearDebug() {
        debugShowAllStations.set(false);
        log.info("Debug overlay cleared");
        return Map.of("message", "Debug overlay cleared.");
    }

    /** Polled by the page every 2 seconds. */
    @GetMapping("/status")
    public Map<String, Object> debugStatus() {
        return Map.of(
                "showAllStations", debugShowAllStations.get(),
                "stationCount", transitGraph.getAllStations().size());
    }

    @GetMapping("/stations")
    public Map<String, List<DebugStation>> debugStations() {
        List<DebugStation> stations = DebugStations.of(transitGraph);
        log.info("Debug stations requested — returning {} connected rail stations", stations.size());
        return Map.of("stations", stations);
    }

    /** The unique station pairs in the loaded timetable graph for the admin visualization. */
    @GetMapping("/network")
    public AdminNetworkGraph debugNetwork() {
        return adminNetworkGraphView.get();
    }

    /** Europe's stations and tracks with their trains per day; the first call after a load takes about 10 s. */
    @GetMapping("/landscape")
    public AdminLandscape debugLandscape() {
        return adminLandscapeView.get();
    }
}
