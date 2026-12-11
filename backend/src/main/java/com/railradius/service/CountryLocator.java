package com.railradius.service;

import com.railradius.util.Coordinates;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Which country a coordinate lies in. Borders come from Natural Earth's 1:10m admin-0 countries, every one with a
 * station or near one ({@code borders/countries.geojson}, written by {@code scripts/borders.sh}, #257): a GeoJSON
 * FeatureCollection of MultiPolygons with an {@code iso} property (ISO 3166-1 alpha-2).
 */
@Component
public class CountryLocator {

    /** Natural Earth's 1:10m coast puts true coastal stations up to ~1 km into the sea (Split, Hong Kong, #264). */
    static final double COUNTRY_TOLERANCE_METERS = 5000;
    private static final String BORDERS_RESOURCE = "borders/countries.geojson";

    private final List<Country> countries;

    public CountryLocator() {
        this(CountryLocator.class.getClassLoader().getResourceAsStream(BORDERS_RESOURCE));
    }

    CountryLocator(InputStream geoJson) {
        if (geoJson == null) throw new IllegalStateException("Missing border file " + BORDERS_RESOURCE);
        try (geoJson) {
            countries = parse(new ObjectMapper().readTree(geoJson));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The ISO code of the country the point lies in or, outside every polygon, of the nearest country within
     * {@link #COUNTRY_TOLERANCE_METERS}; empty at sea or outside the covered countries.
     */
    Optional<String> countryAt(double lat, double lon) {
        return countryAt(lat, lon, null);
    }

    /**
     * As {@link #countryAt(double, double)}, but a point outside every polygon takes preferredIso if that country
     * is within reach: Zhuhai station lies 8 m off Macau's outline and 283 m off China's (#264).
     */
    Optional<String> countryAt(double lat, double lon, String preferredIso) {
        Optional<String> inside = countryContaining(lat, lon);
        return inside.isPresent() ? inside : nearestCountry(lat, lon, preferredIso);
    }

    /** The ISO code of the country whose polygon holds the point, without any tolerance. */
    Optional<String> countryContaining(double lat, double lon) {
        for (Country country : countries) {
            if (!country.box().contains(lat, lon)) continue;
            for (CountryPolygon polygon : country.polygons()) {
                if (polygon.contains(lat, lon)) return Optional.of(country.iso());
            }
        }
        return Optional.empty();
    }

    private Optional<String> nearestCountry(double lat, double lon, String preferredIso) {
        double latMarginDeg = COUNTRY_TOLERANCE_METERS / Coordinates.METERS_PER_DEGREE_LATITUDE;
        double lonMarginDeg = latMarginDeg / Math.cos(Math.toRadians(lat));
        String nearest = null;
        double nearestMeters = COUNTRY_TOLERANCE_METERS;
        for (Country country : countries) {
            if (!country.box().isNear(lat, lon, latMarginDeg, lonMarginDeg)) continue;
            for (CountryPolygon polygon : country.polygons()) {
                if (!polygon.box().isNear(lat, lon, latMarginDeg, lonMarginDeg)) continue;
                double meters = polygon.distanceMeters(lat, lon);
                if (meters <= COUNTRY_TOLERANCE_METERS && country.iso().equals(preferredIso)) {
                    return Optional.of(preferredIso);
                }
                if (meters <= nearestMeters) {
                    nearest = country.iso();
                    nearestMeters = meters;
                }
            }
        }
        return Optional.ofNullable(nearest);
    }

    private static List<Country> parse(JsonNode featureCollection) {
        List<Country> result = new ArrayList<>();
        for (JsonNode feature : featureCollection.get("features")) {
            List<CountryPolygon> polygons = new ArrayList<>();
            for (JsonNode polygon : feature.get("geometry").get("coordinates")) {
                List<double[][]> rings = new ArrayList<>();
                for (JsonNode ring : polygon) {
                    rings.add(parseRing(ring));
                }
                polygons.add(new CountryPolygon(rings, Box.of(rings.getFirst())));
            }
            Box box = polygons.stream().map(CountryPolygon::box).reduce(Box::union).orElseThrow();
            result.add(new Country(feature.get("properties").get("iso").asString(), List.copyOf(polygons), box));
        }
        return result;
    }

    /** [lons, lats] of a GeoJSON ring of [lon, lat] points. */
    private static double[][] parseRing(JsonNode ring) {
        double[] lons = new double[ring.size()];
        double[] lats = new double[ring.size()];
        for (int i = 0; i < ring.size(); i++) {
            lons[i] = ring.get(i).get(0).asDouble();
            lats[i] = ring.get(i).get(1).asDouble();
        }
        return new double[][] {lons, lats};
    }

    /**
     * A country's polygons with the box around all of them: with every country that has a station (#257), most
     * lookups would otherwise check over a thousand polygon boxes.
     */
    private record Country(String iso, List<CountryPolygon> polygons, Box box) {}

    private record Box(double minLat, double maxLat, double minLon, double maxLon) {

        /** The box of a ring given as [lons, lats]. */
        static Box of(double[][] ring) {
            double[] lons = ring[0];
            double[] lats = ring[1];
            double minLat = Double.MAX_VALUE;
            double maxLat = -Double.MAX_VALUE;
            double minLon = Double.MAX_VALUE;
            double maxLon = -Double.MAX_VALUE;
            for (int i = 0; i < lons.length; i++) {
                minLat = Math.min(minLat, lats[i]);
                maxLat = Math.max(maxLat, lats[i]);
                minLon = Math.min(minLon, lons[i]);
                maxLon = Math.max(maxLon, lons[i]);
            }
            return new Box(minLat, maxLat, minLon, maxLon);
        }

        Box union(Box other) {
            return new Box(Math.min(minLat, other.minLat), Math.max(maxLat, other.maxLat),
                    Math.min(minLon, other.minLon), Math.max(maxLon, other.maxLon));
        }

        boolean contains(double lat, double lon) {
            return isNear(lat, lon, 0, 0);
        }

        boolean isNear(double lat, double lon, double latMarginDeg, double lonMarginDeg) {
            return lat >= minLat - latMarginDeg && lat <= maxLat + latMarginDeg
                    && lon >= minLon - lonMarginDeg && lon <= maxLon + lonMarginDeg;
        }
    }

    /** One polygon of a country: its outer ring and holes, with the outer ring's box as a cheap pre-check. */
    private record CountryPolygon(List<double[][]> rings, Box box) {

        /** Even-odd ray casting over all rings, so a point in a hole counts as outside. */
        boolean contains(double lat, double lon) {
            if (!box.contains(lat, lon)) return false;
            boolean inside = false;
            for (double[][] ring : rings) {
                double[] lons = ring[0];
                double[] lats = ring[1];
                for (int i = 0, j = lons.length - 1; i < lons.length; j = i++) {
                    boolean crosses = (lats[i] > lat) != (lats[j] > lat)
                            && lon < (lons[j] - lons[i]) * (lat - lats[i]) / (lats[j] - lats[i]) + lons[i];
                    if (crosses) inside = !inside;
                }
            }
            return inside;
        }

        /** Meters from the point to the nearest edge of any ring, on a flat plane around the point. */
        double distanceMeters(double lat, double lon) {
            double metersPerDegLat = Coordinates.METERS_PER_DEGREE_LATITUDE;
            double metersPerDegLon = metersPerDegLat * Math.cos(Math.toRadians(lat));
            double nearest = Double.MAX_VALUE;
            for (double[][] ring : rings) {
                double[] lons = ring[0];
                double[] lats = ring[1];
                for (int i = 1; i < lons.length; i++) {
                    nearest = Math.min(nearest, segmentDistance(
                            (lons[i - 1] - lon) * metersPerDegLon, (lats[i - 1] - lat) * metersPerDegLat,
                            (lons[i] - lon) * metersPerDegLon, (lats[i] - lat) * metersPerDegLat));
                }
            }
            return nearest;
        }

        /** Distance from the origin to the segment (x1, y1)–(x2, y2). */
        private static double segmentDistance(double x1, double y1, double x2, double y2) {
            double dx = x2 - x1;
            double dy = y2 - y1;
            double lengthSquared = dx * dx + dy * dy;
            double t = lengthSquared == 0 ? 0 : Math.clamp(-(x1 * dx + y1 * dy) / lengthSquared, 0, 1);
            return Math.hypot(x1 + t * dx, y1 + t * dy);
        }
    }
}
