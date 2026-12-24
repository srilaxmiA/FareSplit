package dev.faresplit.flights;

import dev.faresplit.FareSplitProperties;
import dev.faresplit.agent.RunContext;
import dev.faresplit.exec.ScriptRunner;
import dev.faresplit.model.Models.Kind;
import dev.faresplit.model.Models.Leg;
import dev.faresplit.model.Models.Market;
import dev.faresplit.model.Models.Quote;
import dev.faresplit.model.Models.Route;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The single door to flight prices. Runs the flight-search skill script in the caller's sandbox,
 * enforces the per-run search budget, de-duplicates identical searches, and records every result
 * in the run's quote ledger.
 *
 * <p>Flight-API calls are saved twice: identical searches inside a run share one result, and live
 * results are kept between runs for a time-to-live ({@link SearchCache}). A reused result does not
 * count against the run's search budget, and the activity log says how old it is.
 */
@Service
public class FlightSearchService {

    public record SearchResult(List<Quote> quotes, String error) {}

    private final FareSplitProperties props;
    private final JsonMapper json;
    private final SearchCache shared;

    public FlightSearchService(FareSplitProperties props, JsonMapper json, SearchCache shared) {
        this.props = props;
        this.json = json;
        this.shared = shared;
    }

    /** The same request the skill script builds, for when the app fetches on the sandbox's behalf. */
    String serpApiUrl(Kind kind, List<Leg> legs, Market market, int adults, dev.faresplit.model.Models.TripPrefs prefs) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("engine", "google_flights");
        q.put("hl", "en");
        q.put("gl", market.country());
        q.put("currency", market.currency());
        q.put("adults", String.valueOf(adults));
        q.put("travel_class", travelClass(prefs.cabin()));
        if (prefs.maxStops() != null) q.put("stops", String.valueOf(prefs.maxStops() + 1));
        q.put("api_key", props.serpapiKey());
        if (kind == Kind.MULTI_CITY) {
            List<Map<String, String>> mc = new ArrayList<>();
            for (Leg l : legs) {
                Map<String, String> m = new LinkedHashMap<>();
                m.put("departure_id", l.from());
                m.put("arrival_id", l.to());
                m.put("date", l.date().toString());
                mc.add(m);
            }
            q.put("type", "3");
            q.put("multi_city_json", json.writeValueAsString(mc));
        } else {
            q.put("type", "2");
            q.put("departure_id", legs.get(0).from());
            q.put("arrival_id", legs.get(0).to());
            q.put("outbound_date", legs.get(0).date().toString());
        }
        return HostFetch.url("https://serpapi.com/search.json", q);
    }

    public SearchResult search(RunContext ctx, ScriptRunner runner, Market market, Route route, Kind kind,
            int legNumber, int adults) {
        List<Leg> legs = kind == Kind.MULTI_CITY ? route.legs() : List.of(route.legs().get(legNumber - 1));
        List<Map<String, String>> legArgs = new ArrayList<>();
        for (Leg l : legs) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("from", l.from());
            m.put("to", l.to());
            m.put("date", l.date().toString());
            legArgs.add(m);
        }
        String legsJson = json.writeValueAsString(legArgs);
        var prefs = ctx.prefs;
        // Economy with any stops keeps the original key, so results cached before cabins existed still count.
        boolean defaults = prefs.cabin().equals("economy") && prefs.maxStops() == null;
        String cacheKey = market.country() + "|" + market.currency() + "|" + kind + "|" + adults + "|" + legsJson
                + (defaults ? "" : "|" + prefs.cabin() + "|" + (prefs.maxStops() == null ? "any" : prefs.maxStops()));

        Object cached = ctx.searchCache.get(cacheKey);
        String raw;
        if (cached != null) {
            ctx.cacheHits.incrementAndGet();
            raw = (String) cached;
        } else {
            boolean sample = props.sampleData() || ctx.forceSample;
            // Between runs the app keeps what the flight API returned: the raw response when the app
            // fetches (the sandbox still parses it), otherwise the script's output.
            String sharedKey = (props.fetchOnHost() ? "response|" : "output|") + cacheKey;
            SearchCache.Hit kept = sample ? null : shared.get(sharedKey);
            if (kept != null) {
                ctx.cacheHits.incrementAndGet();
                ctx.log("cache", "%s %s %s: reused prices fetched %s ago, no flight-API call".formatted(market.code(),
                        kind == Kind.MULTI_CITY ? "multi-city" : "one-way", path(legs), age(kept.age())));
            } else if (!ctx.takeSearch()) {
                return new SearchResult(List.of(), "SEARCH_BUDGET_EXHAUSTED");
            }
            List<String> args = new ArrayList<>(List.of("--mode", kind == Kind.MULTI_CITY ? "multicity" : "oneway",
                    "--legs", legsJson, "--gl", market.country(), "--currency", market.currency(),
                    "--adults", String.valueOf(adults), "--cabin", prefs.cabin()));
            if (prefs.maxStops() != null) args.addAll(List.of("--max-stops", String.valueOf(prefs.maxStops())));
            Map<String, String> env = new LinkedHashMap<>();
            if (sample) {
                args.add("--sample");
            } else if (!props.fetchOnHost()) {
                env.put("SERPAPI_KEY", props.serpapiKey());
            }
            try {
                if (!sample && props.fetchOnHost()) {
                    byte[] response = kept != null ? kept.value().getBytes(StandardCharsets.UTF_8)
                            : HostFetch.get(serpApiUrl(kind, legs, market, adults, prefs));
                    String file = runner.putFile("serp-" + Integer.toHexString(cacheKey.hashCode()) + ".json", response);
                    args.addAll(List.of("--response-file", file));
                    raw = runner.run("search_flights.py", args, env);
                    if (kept == null && hasOptions(raw)) shared.put(sharedKey, new String(response, StandardCharsets.UTF_8));
                } else if (kept != null) {
                    raw = kept.value();
                } else {
                    raw = runner.run("search_flights.py", args, env);
                    if (!sample && hasOptions(raw)) shared.put(sharedKey, raw);
                }
            } catch (Exception e) {
                return new SearchResult(List.of(), "SEARCH_FAILED: " + e.getMessage());
            }
            ctx.searchCache.put(cacheKey, raw);
        }

        JsonNode node;
        try {
            node = json.readTree(raw.substring(Math.max(0, raw.indexOf('{'))));
        } catch (Exception e) {
            return new SearchResult(List.of(), "SEARCH_FAILED: unreadable script output");
        }
        if (!node.path("error").isNull() && !node.path("error").isMissingNode()) {
            return new SearchResult(List.of(), "SEARCH_FAILED: " + node.path("error").asString());
        }
        String legTag = kind == Kind.MULTI_CITY ? "MC" : "L" + legNumber;
        List<Quote> quotes = new ArrayList<>();
        int n = 1;
        for (JsonNode o : node.path("options")) {
            if (n > 4) break; // keep tool results small: the agent sees at most four options per search
            String id = market.code() + "-" + route.id() + "-" + legTag + "-" + n++;
            Quote q = new Quote(id, market, route.id(), kind, kind == Kind.MULTI_CITY ? 0 : legNumber,
                    new BigDecimal(o.path("price").asString()), o.path("currency").asString(),
                    o.path("airlines").asString(), o.path("depart").asString(), o.path("arrive").asString(),
                    o.path("duration_min").asInt(), o.path("stops").asInt(), node.path("source").asString());
            ctx.ledger.put(id, q);
            quotes.add(q);
        }
        if (quotes.isEmpty() && prefs.maxStops() != null) ctx.stopsLimitHidResults.set(true);
        return new SearchResult(quotes, quotes.isEmpty() ? "NO_RESULTS" : null);
    }

    /** Only results with prices are worth keeping; errors and empty answers are fetched again next time. */
    private boolean hasOptions(String raw) {
        try {
            JsonNode node = json.readTree(raw.substring(Math.max(0, raw.indexOf('{'))));
            return (node.path("error").isNull() || node.path("error").isMissingNode()) && !node.path("options").isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** Google Flights travel_class: 1 economy, 2 premium economy, 3 business. Its stops: 1 nonstop, 2 up to one, 3 up to two. */
    private static String travelClass(String cabin) {
        return switch (cabin) {
            case "premium_economy" -> "2";
            case "business" -> "3";
            default -> "1";
        };
    }

    private static String path(List<Leg> legs) {
        StringBuilder b = new StringBuilder(legs.get(0).from());
        for (Leg l : legs) b.append("→").append(l.to());
        return b.toString();
    }

    private static String age(java.time.Duration d) {
        return d.toMinutes() < 1 ? "under a minute" : d.toMinutes() < 60 ? d.toMinutes() + " min"
                : d.toHours() + " h " + d.toMinutesPart() + " min";
    }
}
