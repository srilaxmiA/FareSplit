package dev.faresplit.agents;

import dev.faresplit.agent.AgentLoop;
import dev.faresplit.agent.Json;
import dev.faresplit.agent.RunContext;
import dev.faresplit.exec.ScriptRunner;
import dev.faresplit.flights.FlightSearchService;
import dev.faresplit.model.Models.AgentStats;
import dev.faresplit.model.Models.DeskAnswer;
import dev.faresplit.model.Models.DeskPick;
import dev.faresplit.model.Models.Kind;
import dev.faresplit.model.Models.Leg;
import dev.faresplit.model.Models.Market;
import dev.faresplit.model.Models.Quote;
import dev.faresplit.model.Models.Route;
import dev.faresplit.skills.SkillRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Agent 2 (one per market, run in parallel): a sub-agent with its own context and its own sandbox.
 * It can only pick a route id and a leg number, so it cannot invent airports, dates or prices. Its
 * answer is a list of quote ids; every id is checked against the ledger, and code fills any gap.
 *
 * <p>Token use: a desk has exactly one skill and always needs it, so code puts that skill in the
 * system prompt instead of spending a model turn on loadSkill. Tool results carry only the columns
 * the skill's rules use (price, duration, stops); airlines and times stay in the ledger.
 */
@Component
public class MarketDeskAgent {

    private static final String SYSTEM = """
            You are the %s fare desk. You price a trip as it is sold in %s, in %s.
            %s
            Reply with JSON only, no prose and no prices, in exactly this shape:
            {"picks":[{"routeId":"R1","multiCityQuoteId":"..","oneWayQuoteIds":["..",".."]}]}
            """;

    private final AgentLoop loop;
    private final FlightSearchService search;
    private final SkillRegistry skills;

    public MarketDeskAgent(AgentLoop loop, FlightSearchService search, SkillRegistry skills) {
        this.loop = loop;
        this.search = search;
        this.skills = skills;
    }

    /** The desk's tools. Arguments are ids and indexes that code validates. */
    public class DeskTools {
        private final RunContext ctx;
        private final ScriptRunner runner;
        private final Market market;
        private final Map<String, Route> routes;
        private final int adults;

        DeskTools(RunContext ctx, ScriptRunner runner, Market market, List<Route> routes, int adults) {
            this.ctx = ctx;
            this.runner = runner;
            this.market = market;
            this.routes = routes.stream().collect(Collectors.toMap(Route::id, r -> r));
            this.adults = adults;
        }

        @Tool(description = "Price a whole route as one multi-city ticket.")
        public String priceMultiCity(@ToolParam(description = "e.g. R1") String routeId) {
            Route route = routes.get(routeId);
            if (route == null) return "INVALID_ROUTE. Valid: " + routes.keySet();
            return render(search.search(ctx, runner, market, route, Kind.MULTI_CITY, 0, adults));
        }

        @Tool(description = "Price one leg of a route as a separate one-way ticket.")
        public String priceOneWay(@ToolParam(description = "e.g. R1") String routeId,
                @ToolParam(description = "starts at 1") int legNumber) {
            Route route = routes.get(routeId);
            if (route == null) return "INVALID_ROUTE. Valid: " + routes.keySet();
            if (legNumber < 1 || legNumber > route.legs().size()) return "INVALID_LEG. Valid: 1 to " + route.legs().size();
            return render(search.search(ctx, runner, market, route, Kind.ONE_WAY, legNumber, adults));
        }

        private String render(FlightSearchService.SearchResult r) {
            if (r.error() != null) return r.error();
            return r.quotes().stream().map(MarketDeskAgent::line).collect(Collectors.joining("\n"));
        }
    }

    /** One option as the desk sees it: quote id | price | duration | stops. Everything else stays in the ledger. */
    static String line(Quote q) {
        return "%s | %s | %dh%02d | %s".formatted(q.id(), q.price().toPlainString(), q.durationMin() / 60,
                q.durationMin() % 60, q.stops() == 0 ? "nonstop" : q.stops() + " stop" + (q.stops() == 1 ? "" : "s"));
    }

    /** Returns one validated pick per route. Never returns an id that is not in the ledger. */
    public List<DeskPick> price(RunContext ctx, ScriptRunner runner, Market market, List<Route> routes, int adults) {
        String name = "desk-" + market.code();
        String task = "Routes to price:\n" + routes.stream()
                .map(r -> r.id() + ": " + r.legs().stream()
                        .map(l -> "leg " + l.number() + " " + l.from() + "→" + l.to() + " on " + l.date())
                        .collect(Collectors.joining(", ")))
                .collect(Collectors.joining("\n"));
        var result = loop.run(new AgentLoop.Spec(name,
                SYSTEM.formatted(market.code(), market.code(), market.currency(), skills.get("flight-search").body()),
                task, List.of(new DeskTools(ctx, runner, market, routes, adults))),
                ctx);
        DeskAnswer answer = Json.parse(result.text(), DeskAnswer.class);

        boolean fallback = false;
        List<DeskPick> picks = new ArrayList<>();
        for (Route route : routes) {
            DeskPick claimed = answer == null || answer.picks() == null ? null
                    : answer.picks().stream().filter(p -> route.id().equals(p.routeId())).findFirst().orElse(null);
            String mc = claimed == null ? null : claimed.multiCityQuoteId();
            if (!valid(ctx, mc, market, route, Kind.MULTI_CITY, 0)) {
                mc = cheapest(ctx, runner, market, route, Kind.MULTI_CITY, 0, adults);
                fallback = true;
            }
            List<String> oneWays = new ArrayList<>();
            for (Leg leg : route.legs()) {
                String id = claimed == null || claimed.oneWayQuoteIds() == null ? null
                        : claimed.oneWayQuoteIds().stream()
                                .filter(q -> valid(ctx, q, market, route, Kind.ONE_WAY, leg.number())).findFirst().orElse(null);
                if (id == null) {
                    id = cheapest(ctx, runner, market, route, Kind.ONE_WAY, leg.number(), adults);
                    fallback = true;
                }
                oneWays.add(id); // may be null when nothing is sold for this leg
            }
            picks.add(new DeskPick(route.id(), mc, oneWays));
        }
        if (fallback) ctx.log(name, "some picks were missing or invalid; code filled them from the ledger");
        ctx.agentStats.add(new AgentStats(name, result.reason().name(), result.steps(), result.toolCalls(),
                result.promptTokens(), result.completionTokens(), fallback));
        return picks;
    }

    private static boolean valid(RunContext ctx, String id, Market market, Route route, Kind kind, int leg) {
        Quote q = id == null ? null : ctx.ledger.get(id);
        return q != null && q.market().equals(market) && q.routeId().equals(route.id()) && q.kind() == kind
                && q.legNumber() == leg;
    }

    /** Deterministic fallback: cheapest ledger quote, searching first if the agent never did. */
    private String cheapest(RunContext ctx, ScriptRunner runner, Market market, Route route, Kind kind, int leg, int adults) {
        search.search(ctx, runner, market, route, kind, leg, adults);
        return ctx.ledger.values().stream()
                .filter(q -> q.market().equals(market) && q.routeId().equals(route.id()) && q.kind() == kind && q.legNumber() == leg)
                .min(Comparator.comparing(Quote::price)).map(Quote::id).orElse(null);
    }
}
