package com.repunkt.maps;

import org.json.JSONException;
import org.json.JSONObject;

/** A named point: a search result, a saved place or the current target. */
final class Place {
    final String name, sub;        // sub = second line (address), may be null
    final double lat, lon;
    /** Optional bounding box from the geocoder {south, north, west, east}; null = none. */
    double[] box;

    Place(String name, String sub, double lat, double lon) {
        this.name = name; this.sub = sub; this.lat = lat; this.lon = lon;
    }

    JSONObject json() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("name", name);
        if (sub != null) o.put("sub", sub);
        o.put("lat", lat);
        o.put("lon", lon);
        return o;
    }

    static Place from(JSONObject o) {
        return new Place(o.optString("name", ""), o.has("sub") ? o.optString("sub") : null,
                o.optDouble("lat", 0), o.optDouble("lon", 0));
    }
}
