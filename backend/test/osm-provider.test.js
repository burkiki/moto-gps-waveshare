import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";

import {
  createPhotonProvider,
  createValhallaProvider,
  decodePolyline6,
  mapValhallaManeuver,
  preferredLanguage,
  transformPhotonCities,
  transformPhotonPlaces,
  transformValhallaRoutes,
} from "../src/osm-provider.js";
import { createGateway } from "../src/gateway.js";

async function fixture(name) {
  return JSON.parse(await readFile(new URL(`../fixtures/${name}`, import.meta.url), "utf8"));
}

const amsterdam = { coordinate_system: "WGS84", longitude_deg: 4.8925, latitude_deg: 52.3731 };
const utrecht = { coordinate_system: "WGS84", longitude_deg: 5.1214, latitude_deg: 52.0907 };
const routeRequest = {
  protocol_version: 1, request_id: 7, route_mode: "driving", is_reroute: false,
  origin: amsterdam, destination: utrecht,
};

test("decodes Valhalla polyline6 shapes", () => {
  // Reference vector from the polyline algorithm documentation, at precision 6.
  assert.deepEqual(decodePolyline6("_izlhA~rlgdF_{geC~ywl@_kwzCn`{nI"), [
    { longitude_deg: -120.2, latitude_deg: 38.5 },
    { longitude_deg: -120.95, latitude_deg: 40.7 },
    { longitude_deg: -126.453, latitude_deg: 43.252 },
  ]);
});

test("maps Valhalla maneuver types onto protocol maneuvers", () => {
  assert.equal(mapValhallaManeuver(10), "right");
  assert.equal(mapValhallaManeuver(15), "left");
  assert.equal(mapValhallaManeuver(9), "slight_right");
  assert.equal(mapValhallaManeuver(24), "slight_left");
  assert.equal(mapValhallaManeuver(26), "roundabout");
  assert.equal(mapValhallaManeuver(27), "exit");
  assert.equal(mapValhallaManeuver(5), "arrive");
  assert.equal(mapValhallaManeuver(99), "unknown");
});

test("converts a real Amsterdam to Utrecht trip with alternatives", async () => {
  const payload = await fixture("valhalla-route-amsterdam-utrecht.json");
  const routes = transformValhallaRoutes(payload, { generatedAtMs: 1 });
  assert.equal(routes.length, 3);
  const [route] = routes;
  assert.equal(route.provider, "osm");
  assert.equal(route.coordinate_system, "GCJ-02");
  assert.equal(route.total_distance_m, 53129);
  assert.equal(route.total_duration_s, 3014);
  assert.ok(route.polyline.length >= 2 && route.polyline.length <= 8192);
  // Outside mainland China the GCJ-02 boundary is the identity.
  assert.deepEqual(route.polyline[0], { longitude_deg: 4.893207, latitude_deg: 52.372956 });
  assert.ok(Math.abs(route.polyline.at(-1).latitude_deg - utrecht.latitude_deg) < 0.01);
  assert.equal(route.maneuvers[0].type, "slight_right");
  assert.equal(route.maneuvers[0].route_offset_m, 589);
  assert.equal(route.maneuvers[0].road_name, "Prins Hendrikkade");
  const roundabout = route.maneuvers.find((m) => m.type === "roundabout");
  assert.equal(roundabout.roundabout_exit, 2);
  const last = route.maneuvers.at(-1);
  assert.equal(last.type, "arrive");
  assert.ok(Math.abs(last.route_offset_m - route.total_distance_m) < 50);
  for (let i = 1; i < route.maneuvers.length; i += 1) {
    assert.ok(route.maneuvers[i].route_offset_m >= route.maneuvers[i - 1].route_offset_m);
  }
  assert.deepEqual(route.traffic, []);
  assert.notEqual(routes[1].route_id, route.route_id);
});

test("sends a motorcycle request in the rider's language and reports no-route errors", async () => {
  const payload = await fixture("valhalla-route-amsterdam-utrecht.json");
  const calls = [];
  const provider = createValhallaProvider({
    fetchImpl: async (url, init) => {
      calls.push({ url: String(url), body: JSON.parse(init.body) });
      return new Response(JSON.stringify(payload), { status: 200 });
    },
  });
  const route = await provider.planRoute(routeRequest, { acceptLanguage: "nl-NL,nl;q=0.9,en;q=0.8" });
  assert.equal(route.provider, "osm");
  assert.equal(calls[0].url, "https://valhalla1.openstreetmap.de/route");
  assert.equal(calls[0].body.costing, "motorcycle");
  assert.equal(calls[0].body.alternates, 0);
  assert.equal(calls[0].body.directions_options.language, "nl-NL");
  assert.equal(calls[0].body.locations[0].lat, 52.3731);

  const options = await provider.planRouteOptions(routeRequest, { acceptLanguage: "xx" });
  assert.equal(options.length, 3);
  assert.equal(calls[1].body.alternates, 2);
  assert.equal(calls[1].body.directions_options.language, "en-US");

  const failing = createValhallaProvider({
    fetchImpl: async () => new Response('{"error_code":442,"error":"No path could be found"}', { status: 400 }),
  });
  await assert.rejects(failing.planRoute(routeRequest), { code: "NO_ROUTE", retryable: false });
});

test("refuses a plain-HTTP remote router", () => {
  assert.throws(() => createValhallaProvider({ endpoint: "http://router.example" }), { code: "SERVER_MISCONFIGURED" });
});

test("converts Photon places into protocol places with WGS84 positions", async () => {
  const result = transformPhotonPlaces(await fixture("photon-places-rijksmuseum.json"), {
    keywords: "Rijksmuseum", origin: amsterdam,
  });
  assert.equal(result.places.length, 2);
  const [museum] = result.places;
  assert.equal(museum.id, "osm-W29989787");
  assert.equal(museum.name, "Rijksmuseum");
  assert.equal(museum.city, "Amsterdam");
  assert.equal(museum.address, "Paulus Potterstraat, 1071 CZ");
  assert.equal(museum.location.coordinate_system, "WGS84");
  assert.equal(museum.location.longitude_deg, 4.8850395);
  assert.ok(museum.distance_m > 1000 && museum.distance_m < 2000);
});

test("converts Photon city extents into download bounds", async () => {
  const { cities } = transformPhotonCities(await fixture("photon-cities-utrecht.json"));
  assert.ok(cities.length >= 1);
  assert.equal(cities[0].name, "Utrecht");
  assert.deepEqual(cities[0].bounds_wgs84, [4.970096, 52.026282, 5.195155, 52.1420506]);
  assert.equal(cities[0].detail, "Utrecht · Nederland");
});

test("Photon requests carry location bias and a supported language only", async () => {
  const urls = [];
  const payload = await fixture("photon-places-rijksmuseum.json");
  const provider = createPhotonProvider({
    fetchImpl: async (url) => { urls.push(new URL(url)); return new Response(JSON.stringify(payload)); },
  });
  await provider.searchPlaces({ keywords: "Rijksmuseum", origin: amsterdam }, { acceptLanguage: "nl-NL, en;q=0.5" });
  assert.equal(urls[0].pathname, "/api");
  assert.equal(urls[0].searchParams.get("lat"), "52.37310");
  assert.equal(urls[0].searchParams.get("lang"), "en");
  await provider.searchCities({ keywords: "Utrecht" }, { acceptLanguage: "nl" });
  assert.deepEqual(urls[1].searchParams.getAll("layer"), ["city", "district", "county"]);
  assert.equal(urls[1].searchParams.get("lang"), null);
});

test("preferredLanguage reads Accept-Language in order", () => {
  assert.equal(preferredLanguage("nl-NL,en;q=0.8", new Set(["en", "nl"])), "nl");
  assert.equal(preferredLanguage("ja, de", new Set(["en", "de"])), "de");
  assert.equal(preferredLanguage("", new Set(["en"])), null);
});

test("gateway reports osm mode as live and forwards the rider's language", async () => {
  let seen;
  const server = createGateway({
    providerMode: "osm",
    provider: {
      async planRoute(_body, options) { seen = options; throw Object.assign(new Error("x"), { code: "NO_ROUTE", retryable: false }); },
      async searchPlaces(query) { return { protocol_version: 1, query: query.keywords, places: [] }; },
    },
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const health = await (await fetch(`${base}/healthz`)).json();
    assert.equal(health.ready_for_live_navigation, true);
    assert.equal(health.capabilities.route_planning, true);
    assert.equal(health.capabilities.route_traffic, false);
    const response = await fetch(`${base}/v1/routes`, {
      method: "POST", headers: { "Content-Type": "application/json", "Accept-Language": "nl-NL" },
      body: JSON.stringify(routeRequest),
    });
    assert.equal(response.status, 503);
    assert.equal(seen.acceptLanguage, "nl-NL");
  } finally {
    server.close();
  }
});
