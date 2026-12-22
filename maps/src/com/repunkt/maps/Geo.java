package com.repunkt.maps;

import android.location.Location;
import java.util.Locale;

/**
 * Web-Mercator maths (the projection of the OSM tiles) and distance/bearing helpers.
 *
 * World pixel coordinates at zoom z run from 0 to 256·2^z, x eastwards from 180° W, y southwards
 * from 85.05° N.
 */
final class Geo {
    static final int TILE = 256;
    static final double MAX_LAT = 85.05112878;

    private Geo() { }

    static double world(int z) { return TILE * (double) (1 << z); }

    static double lonToX(double lon, int z) { return (lon + 180) / 360 * world(z); }

    static double latToY(double lat, int z) {
        double r = Math.toRadians(clampLat(lat));
        return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * world(z);
    }

    static double xToLon(double x, int z) {
        double w = world(z);
        x = ((x % w) + w) % w;                       // wrap round the date line
        return x / w * 360 - 180;
    }

    static double yToLat(double y, int z) {
        double n = Math.PI * (1 - 2 * y / world(z));
        return clampLat(Math.toDegrees(Math.atan(Math.sinh(n))));
    }

    static double clampLat(double lat) { return Math.max(-MAX_LAT, Math.min(MAX_LAT, lat)); }

    /** Ground metres per screen pixel at this latitude and zoom. */
    static double metresPerPixel(double lat, int z) {
        return 156543.03392 * Math.cos(Math.toRadians(lat)) / (1 << z);
    }

    /** {distance in metres, initial bearing in degrees 0..360} from a to b. */
    static float[] distance(double lat1, double lon1, double lat2, double lon2) {
        float[] r = new float[2];
        Location.distanceBetween(lat1, lon1, lat2, lon2, r);
        r[1] = (r[1] + 360) % 360;
        return r;
    }

    static String formatDistance(double m) {
        if (m < 1000) return Math.round(m) + " m";
        if (m < 10000) return String.format(Locale.US, "%.1f km", m / 1000);
        return Math.round(m / 1000) + " km";
    }

    static final String[] COMPASS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    static String compass(double bearing) {
        return COMPASS[(int) Math.round(((bearing % 360) + 360) % 360 / 45) % 8];
    }

    static String coords(double lat, double lon) {
        return String.format(Locale.US, "%.5f, %.5f", lat, lon);
    }

    /** Largest zoom (within lo..hi) at which the box south/north/west/east fits w×h pixels. */
    static int fitZoom(double s, double n, double west, double e, int w, int h, int lo, int hi) {
        for (int z = hi; z > lo; z--) {
            double dx = Math.abs(lonToX(e, z) - lonToX(west, z)), dy = Math.abs(latToY(s, z) - latToY(n, z));
            if (dx <= w && dy <= h) return z;
        }
        return lo;
    }
}
