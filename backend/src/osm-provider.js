import { createHash } from "node:crypto";

import { wgs84ToGcj02 } from "./coordinates.js";
import { readLimitedBody } from "./map-http.js";
import { fetchGetWithTransientRetry, isTransientUpstreamStatus } from "./upstream-retry.js";

// OpenStreetMap-based providers for regions AMap does not cover (Europe and
// elsewhere): Valhalla for routing, Photon for place and city search. Both
// public endpoints below are community services with fair-use limits; point
// MOTO_OSM_ROUTER_URL / MOTO_OSM_GEOCODER_URL at your own instances for real use.
export const DEFAULT_VALHALLA_URL = "https://valhalla1.openstreetmap.de";
export const DEFAULT_PHOTON_URL = "https://photon.komoot.io";

const MAX_POLYLINE_POINTS = 8192;
const MAX_MANEUVERS = 512;
const MAX_PLACES = 12;
const MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
const USER_AGENT = "Glimpse-gateway/0.1 (+https://github.com/mx3353672833-debug/moto-gps-waveshare)";

// Valhalla narrative languages offered to riders; anything else uses the default.
const VALHALLA_LANGUAGES = new Map([
  ["en", "en-US"], ["nl", "nl-NL"], ["de", "de-DE"], ["fr", "fr-FR"], ["it", "it-IT"],
  ["es", "es-ES"], ["pt", "pt-PT"], ["pl", "pl-PL"], ["cs", "cs-CZ"], ["da", "da-DK"],
  ["sv", "sv-SE"], ["nb", "nb-NO"], ["fi", "fi-FI"], ["hu", "hu-HU"], ["ro", "ro-RO"],
  ["sk", "sk-SK"], ["sl", "sl-SI"], ["el", "el-GR"], ["tr", "tr-TR"], ["uk", "uk-UA"],
  ["ru", "ru-RU"], ["ca", "ca-ES"], ["bg", "bg-BG"], ["zh", "zh-CN"],
]);
// Photon's public index only carries these name languages.
const PHOTON_LANGUAGES = new Set(["en", "de", "fr"]);

export class OsmProviderError extends Error {
  constructor(code, message, { retryable = true } = {}) {
    super(message);
    this.name = "OsmProviderError";
    this.code = code;
    this.retryable = retryable;
  }
}

/** First supported primary language tag from an Accept-Language header, or null. */
export function preferredLanguage(header, supported) {
  for (const part of String(header ?? "").split(",")) {
    const tag = part.split(";")[0].trim().toLowerCase().split("-")[0];
    if (tag && (supported instanceof Map ? supported.has(tag) : supported.has(tag))) return tag;
  }
  return null;
}

function compactText(value, maximumLength) {
  if (Array.isArray(value)) value = value.filter(Boolean).join("/");
  return String(value ?? "").trim().slice(0, maximumLength);
}

function rounded(value, digits = 2) {
  return Number(value.toFixed(digits));
}

function validPoint(longitudeDeg, latitudeDeg) {
  return Number.isFinite(longitudeDeg) && Number.isFinite(latitudeDeg) &&
    Math.abs(longitudeDeg) <= 180 && Math.abs(latitudeDeg) <= 90;
}

/** Decodes a Valhalla shape (Google polyline algorithm with 1e6 precision). */
export function decodePolyline6(encoded) {
  if (typeof encoded !== "string" || encoded === "") return [];
  const points = [];
  let index = 0, latitude = 0, longitude = 0;
  const next = () => {
    let result = 0, shift = 0, byte;
    do {
      if (index >= encoded.length) throw new OsmProviderError("INVALID_POLYLINE", "router returned a truncated shape");
      byte = encoded.charCodeAt(index++) - 63;
      result |= (byte & 0x1f) << shift;
      shift += 5;
    } while (byte >= 0x20 && shift < 35);
    return result & 1 ? ~(result >> 1) : result >> 1;
  };
  while (index < encoded.length) {
    latitude += next();
    longitude += next();
    const point = { longitude_deg: longitude / 1e6, latitude_deg: latitude / 1e6 };
    if (!validPoint(point.longitude_deg, point.latitude_deg)) {
      throw new OsmProviderError("INVALID_POLYLINE", "router returned an invalid shape point");
    }
    points.push(point);
  }
  return points;
}

// Valhalla DirectionsLeg.Maneuver.Type values.
const START_TYPES = new Set([1, 2, 3]);
const MANEUVER_TYPES = new Map([
  [4, "arrive"], [5, "arrive"], [6, "arrive"],
  [7, "continue"], [8, "continue"], [17, "continue"], [22, "continue"], [25, "continue"],
  [9, "slight_right"], [18, "slight_right"], [20, "slight_right"], [23, "slight_right"], [37, "slight_right"],
  [16, "slight_left"], [19, "slight_left"], [21, "slight_left"], [24, "slight_left"], [38, "slight_left"],
  [10, "right"], [11, "sharp_right"], [12, "u_turn_right"],
  [15, "left"], [14, "sharp_left"], [13, "u_turn_left"],
  [26, "roundabout"], [27, "exit"],
]);

export function mapValhallaManeuver(type) {
  return MANEUVER_TYPES.get(Number(type)) ?? "unknown";
}

/**
 * Converts one Valhalla trip (units: kilometers) into a protocol v1 route.
 * Coordinates pass through the same WGS84 -> GCJ-02 boundary as AMap
 * routes; outside mainland China that transform is the identity.
 */
export function transformValhallaTrip(trip, { generatedAtMs = Date.now() } = {}) {
  const legs = Array.isArray(trip?.legs) ? trip.legs : [];
  if (legs.length === 0) throw new OsmProviderError("NO_ROUTE", "router returned no usable route", { retryable: false });

  const polyline = [];
  const maneuvers = [];
  let offsetM = 0;
  for (const leg of legs) {
    for (const point of decodePolyline6(leg.shape)) {
      const converted = wgs84ToGcj02(point);
      const previous = polyline.at(-1);
      const next = { longitude_deg: converted.longitude_deg, latitude_deg: converted.latitude_deg };
      if (!previous || previous.longitude_deg !== next.longitude_deg || previous.latitude_deg !== next.latitude_deg) {
        polyline.push(next);
      }
    }
    for (const maneuver of Array.isArray(leg.maneuvers) ? leg.maneuvers : []) {
      const lengthM = Math.max(0, Number(maneuver?.length) * 1000 || 0);
      // A Valhalla maneuver happens where it begins; the protocol records the
      // route offset of the action, so a step's offset is the distance before it.
      if (!START_TYPES.has(Number(maneuver?.type))) {
        maneuvers.push({
          id: maneuvers.length + 1,
          type: mapValhallaManeuver(maneuver?.type),
          route_offset_m: rounded(offsetM),
          road_name: compactText(maneuver?.street_names ?? maneuver?.begin_street_names, 96),
          instruction: compactText(maneuver?.instruction, 256),
          roundabout_exit: Number(maneuver?.type) === 26
            ? Math.min(32, Math.max(0, Math.trunc(Number(maneuver?.roundabout_exit_count) || 0))) : 0,
        });
      }
      offsetM += lengthM;
    }
  }

  if (polyline.length < 2) throw new OsmProviderError("INVALID_POLYLINE", "route has fewer than two points");
  if (polyline.length > MAX_POLYLINE_POINTS) {
    // Long trips exceed the phone protocol's point budget; thin evenly but keep both ends.
    const step = (polyline.length - 1) / (MAX_POLYLINE_POINTS - 1);
    const thinned = Array.from({ length: MAX_POLYLINE_POINTS }, (_, i) => polyline[Math.round(i * step)]);
    polyline.length = 0;
    polyline.push(...thinned);
  }
  if (maneuvers.length > MAX_MANEUVERS) {
    throw new OsmProviderError("ROUTE_TOO_LARGE", "route contains too many maneuvers", { retryable: false });
  }

  const summaryLengthM = Number(trip?.summary?.length) * 1000;
  const totalDistanceM = rounded(summaryLengthM > 0 ? summaryLengthM : offsetM);
  const totalDurationS = Math.max(0, Math.round(Number(trip?.summary?.time) || 0));
  if (!(totalDistanceM > 0)) throw new OsmProviderError("NO_ROUTE", "router returned an empty route", { retryable: false });
  const signature = JSON.stringify({ totalDistanceM, totalDurationS, first: polyline[0], last: polyline.at(-1), n: polyline.length });

  return {
    schema_version: 1,
    route_id: `osm-${createHash("sha256").update(signature).digest("hex").slice(0, 20)}`,
    provider: "osm",
    coordinate_system: "GCJ-02",
    generated_at_ms: Math.max(0, Math.trunc(Number(generatedAtMs) || 0)),
    total_distance_m: totalDistanceM,
    total_duration_s: totalDurationS,
    polyline,
    maneuvers,
    traffic: [],
  };
}

export function transformValhallaRoutes(payload, { generatedAtMs = Date.now(), maximumRoutes = 3 } = {}) {
  if (!payload || typeof payload !== "object" || !payload.trip) {
    throw new OsmProviderError("NO_ROUTE", "router returned no usable route", { retryable: false });
  }
  const trips = [payload.trip, ...(Array.isArray(payload.alternates) ? payload.alternates.map((a) => a?.trip) : [])]
    .filter(Boolean)
    .slice(0, Math.min(3, Math.max(1, maximumRoutes)));
  return trips.map((trip) => transformValhallaTrip(trip, { generatedAtMs }));
}

function httpsUrl(value, label) {
  let url;
  try {
    url = new URL(value);
  } catch {
    throw new OsmProviderError("SERVER_MISCONFIGURED", `${label} is not a valid URL`, { retryable: false });
  }
  if (url.protocol !== "https:" && url.hostname !== "127.0.0.1" && url.hostname !== "localhost") {
    throw new OsmProviderError("SERVER_MISCONFIGURED", `${label} must use HTTPS`, { retryable: false });
  }
  return url;
}

async function readJson(response, label) {
  try {
    return JSON.parse((await readLimitedBody(response, MAX_RESPONSE_BYTES)).toString("utf8"));
  } catch {
    throw new OsmProviderError("PROVIDER_INVALID_JSON", `${label} returned invalid JSON`);
  }
}

function timeoutCode(deadline, error) {
  return deadline.aborted || error?.name === "TimeoutError" ? "PROVIDER_TIMEOUT" : "PROVIDER_UNAVAILABLE";
}

export function createValhallaProvider({
  endpoint = DEFAULT_VALHALLA_URL,
  costing = "motorcycle",
  language = "en-US",
  fetchImpl = globalThis.fetch,
  timeoutMs = 12_000,
  clock = Date.now,
} = {}) {
  if (typeof fetchImpl !== "function") throw new TypeError("fetchImpl must be a function");
  const routeUrl = new URL("route", httpsUrl(endpoint.endsWith("/") ? endpoint : `${endpoint}/`, "router URL"));
  if (!["motorcycle", "auto", "motor_scooter"].includes(costing)) {
    throw new OsmProviderError("SERVER_MISCONFIGURED", "unsupported router costing", { retryable: false });
  }

  async function fetchRoutes(request, alternates, { signal, acceptLanguage } = {}) {
    const tag = preferredLanguage(acceptLanguage, VALHALLA_LANGUAGES);
    const body = {
      locations: [
        { lat: request.origin.latitude_deg, lon: request.origin.longitude_deg, type: "break" },
        { lat: request.destination.latitude_deg, lon: request.destination.longitude_deg, type: "break" },
      ],
      costing,
      alternates,
      directions_options: { units: "kilometers", language: tag ? VALHALLA_LANGUAGES.get(tag) : language },
    };
    const deadline = AbortSignal.timeout(timeoutMs);
    const requestSignal = signal ? AbortSignal.any([deadline, signal]) : deadline;
    let response;
    try {
      response = await fetchImpl(routeUrl, {
        method: "POST",
        headers: { "Content-Type": "application/json", Accept: "application/json", "User-Agent": USER_AGENT },
        body: JSON.stringify(body),
        signal: requestSignal,
      });
    } catch (error) {
      throw new OsmProviderError(timeoutCode(deadline, error), "route service is unavailable");
    }
    if (response.status === 400) {
      // Valhalla reports "no route between these points" and similar as 400.
      await response.body?.cancel?.();
      throw new OsmProviderError("NO_ROUTE", "no route found between these points", { retryable: false });
    }
    if (!response.ok) {
      await response.body?.cancel?.();
      throw new OsmProviderError("PROVIDER_HTTP_ERROR", `route service returned HTTP ${response.status}`, {
        retryable: isTransientUpstreamStatus(response.status) || response.status === 429,
      });
    }
    return readJson(response, "route service");
  }

  return {
    async planRoute(request, options = {}) {
      const payload = await fetchRoutes(request, 0, options);
      return transformValhallaRoutes(payload, { generatedAtMs: clock(), maximumRoutes: 1 })[0];
    },
    async planRouteOptions(request, options = {}) {
      const payload = await fetchRoutes(request, 2, options);
      return transformValhallaRoutes(payload, { generatedAtMs: clock(), maximumRoutes: 3 });
    },
  };
}

function distanceMetres(left, right) {
  const toRadians = (degrees) => (degrees * Math.PI) / 180;
  const dLat = toRadians(right.latitude_deg - left.latitude_deg);
  const dLon = toRadians(right.longitude_deg - left.longitude_deg);
  const a = Math.sin(dLat / 2) ** 2 +
    Math.cos(toRadians(left.latitude_deg)) * Math.cos(toRadians(right.latitude_deg)) * Math.sin(dLon / 2) ** 2;
  return Math.round(6_371_000 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a)));
}

export function transformPhotonPlaces(payload, query) {
  const places = [];
  const seen = new Set();
  for (const feature of Array.isArray(payload?.features) ? payload.features : []) {
    const properties = feature?.properties ?? {};
    const [longitudeDeg, latitudeDeg] = Array.isArray(feature?.geometry?.coordinates)
      ? feature.geometry.coordinates.map(Number) : [];
    if (!validPoint(longitudeDeg, latitudeDeg)) continue;
    const street = compactText([properties.street, properties.housenumber].filter(Boolean).join(" "), 120);
    const name = compactText(properties.name || street || properties.city, 96);
    if (!name) continue;
    const id = compactText(`osm-${properties.osm_type ?? "X"}${properties.osm_id ?? places.length}`, 64);
    if (seen.has(id)) continue;
    seen.add(id);
    const city = compactText(properties.city ?? properties.county ?? properties.state, 32);
    const district = compactText(properties.district ?? properties.locality, 32);
    const location = { coordinate_system: "WGS84", longitude_deg: longitudeDeg, latitude_deg: latitudeDeg };
    const place = {
      id,
      name,
      address: compactText([street !== name ? street : "", properties.postcode].filter(Boolean).join(", "), 160),
      city,
      district,
      display_area: [city, district || properties.country].filter(Boolean).map((v) => compactText(v, 32)).join(" · "),
      location,
    };
    if (query?.origin) place.distance_m = distanceMetres(query.origin, location);
    places.push(place);
    if (places.length >= MAX_PLACES) break;
  }
  return { protocol_version: 1, query: compactText(query?.keywords, 80), places };
}

export function transformPhotonCities(payload) {
  const cities = [];
  const seen = new Set();
  for (const feature of Array.isArray(payload?.features) ? payload.features : []) {
    const p = feature?.properties ?? {};
    const extent = Array.isArray(p.extent) ? p.extent.map(Number) : [];
    if (extent.length !== 4) continue;
    // Photon extents are [west, north, east, south].
    const [west, north, east, south] = extent;
    if (!validPoint(west, north) || !validPoint(east, south) || !(west < east) || !(south < north)) continue;
    const id = compactText(`osm-${p.osm_type ?? "X"}${p.osm_id ?? cities.length}`, 64);
    const name = compactText(p.name, 80);
    if (!name || seen.has(id)) continue;
    seen.add(id);
    cities.push({
      id,
      name,
      detail: [p.state, p.country].filter(Boolean).map((v) => compactText(v, 40)).join(" · "),
      bounds_wgs84: [west, south, east, north],
    });
    if (cities.length >= 20) break;
  }
  return { cities };
}

export function createPhotonProvider({
  endpoint = DEFAULT_PHOTON_URL,
  fetchImpl = globalThis.fetch,
  timeoutMs = 9_000,
  maxAttempts = 2,
  retryDelayMs = 150,
} = {}) {
  if (typeof fetchImpl !== "function") throw new TypeError("fetchImpl must be a function");
  const apiUrl = new URL("api", httpsUrl(endpoint.endsWith("/") ? endpoint : `${endpoint}/`, "geocoder URL"));

  async function fetchPhoton(params, { signal } = {}) {
    const url = new URL(apiUrl);
    for (const [name, value] of params) url.searchParams.append(name, value);
    const deadline = AbortSignal.timeout(timeoutMs);
    const requestSignal = signal ? AbortSignal.any([deadline, signal]) : deadline;
    let response;
    try {
      response = await fetchGetWithTransientRetry(fetchImpl, url, {
        headers: { Accept: "application/json", "User-Agent": USER_AGENT },
        signal: requestSignal,
        maxAttempts,
        retryDelayMs,
      });
    } catch (error) {
      throw new OsmProviderError(timeoutCode(deadline, error), "place search is unavailable");
    }
    if (!response.ok) {
      await response.body?.cancel?.();
      throw new OsmProviderError("PROVIDER_HTTP_ERROR", `place search returned HTTP ${response.status}`, {
        retryable: isTransientUpstreamStatus(response.status) || response.status === 429,
      });
    }
    return readJson(response, "place search");
  }

  return {
    async searchPlaces(query, { signal, acceptLanguage } = {}) {
      const params = [["q", query.keywords], ["limit", String(MAX_PLACES)]];
      if (query.origin) {
        params.push(["lat", query.origin.latitude_deg.toFixed(5)], ["lon", query.origin.longitude_deg.toFixed(5)]);
      }
      const lang = preferredLanguage(acceptLanguage, PHOTON_LANGUAGES);
      if (lang) params.push(["lang", lang]);
      return transformPhotonPlaces(await fetchPhoton(params, { signal }), query);
    },
    async searchCities({ keywords } = {}, { signal, acceptLanguage } = {}) {
      const params = [["q", keywords], ["limit", "10"], ["layer", "city"], ["layer", "district"], ["layer", "county"]];
      const lang = preferredLanguage(acceptLanguage, PHOTON_LANGUAGES);
      if (lang) params.push(["lang", lang]);
      return transformPhotonCities(await fetchPhoton(params, { signal }));
    },
  };
}
