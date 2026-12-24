package dev.faresplit;

import dev.faresplit.agent.RunContext;
import dev.faresplit.agents.AdvisorAgent;
import dev.faresplit.agents.IntakeAgent;
import dev.faresplit.agents.MarketDeskAgent;
import dev.faresplit.exec.ScriptRunner;
import dev.faresplit.flights.FareCalculator;
import dev.faresplit.flights.FxService;
import dev.faresplit.flights.TripPlanner;
import dev.faresplit.model.Models.Advice;
import dev.faresplit.model.Models.DeskPick;
import dev.faresplit.model.Models.FareReport;
import dev.faresplit.model.Models.Market;
import dev.faresplit.model.Models.Option;
import dev.faresplit.model.Models.Route;
import dev.faresplit.model.Models.TripRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.springframework.stereotype.Service;

/**
 * Orchestrator-workers. The orchestrator is plain code: it plans, fans out one desk sub-agent per
 * market (each with a fresh context and its own sandbox), then merges their structured results.
 * Agents never see each other's conversations.
 */
@Service
public class Orchestrator {

    private final FareSplitProperties props;
    private final IntakeAgent intake;
    private final MarketDeskAgent desk;
    private final AdvisorAgent advisor;
    private final TripPlanner planner;
    private final FareCalculator calculator;
    private final FxService fx;
    private final ScriptRunner.Factory runners;
    private final dev.faresplit.agent.AgentLoop loop;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    /** App-wide cap on sandboxes in use, across all concurrent runs. */
    private final Semaphore deskSlots;

    public Orchestrator(FareSplitProperties props, IntakeAgent intake, MarketDeskAgent desk, AdvisorAgent advisor,
            TripPlanner planner, FareCalculator calculator, FxService fx, ScriptRunner.Factory runners,
            dev.faresplit.agent.AgentLoop loop) {
        this.loop = loop;
        this.props = props;
        this.intake = intake;
        this.desk = desk;
        this.advisor = advisor;
        this.planner = planner;
        this.calculator = calculator;
        this.fx = fx;
        this.runners = runners;
        this.deskSlots = new Semaphore(props.maxParallelDesks());
    }

    /** A finished run plus its quote ledger, for evals that score the agents' choices. */
    public record RunResult(FareReport report, Map<String, dev.faresplit.model.Models.Quote> ledger, FxService.Rates rates) {}

    public FareReport run(String request, BiConsumer<String, Object> events) {
        return runDetailed(request, events).report();
    }

    public RunResult runDetailed(String request, BiConsumer<String, Object> events) {
        return runDetailed(request, events, false);
    }

    /** forceSample: price this run on sample fares even if a flight API key is set (public demo limit reached). */
    public RunResult runDetailed(String request, BiConsumer<String, Object> events, boolean forceSample) {
        return runDetailed(request, events, forceSample, dev.faresplit.model.Models.TripPrefs.DEFAULT);
    }

    /** prefs: the cabin and stops limit the traveller chose. They apply to every search in the run. */
    public RunResult runDetailed(String request, BiConsumer<String, Object> events, boolean forceSample,
            dev.faresplit.model.Models.TripPrefs prefs) {
        RunContext ctx = new RunContext(props.maxSearchesPerRun(), events);
        ctx.prefs = prefs;
        ctx.forceSample = forceSample && !props.sampleData();
        if (ctx.forceSample) {
            ctx.warnings.add("The live-price limit for this public demo has been reached, so this run uses sample fares.");
        }

        ctx.emit("stage", "Understanding the trip");
        TripRequest trip = intake.parse(request, ctx).withPrefs(prefs);
        ctx.log("plan", "cabin " + prefs.cabinLabel() + " · " + prefs.stopsLabel());
        List<Route> routes = planner.routes(trip);
        List<Market> markets = planner.markets(trip, props.maxMarkets());
        String home = markets.get(0).currency();
        ctx.emit("plan", Map.of("trip", trip, "routes", routes.stream().map(r -> r.id() + " " + r.path()).toList(),
                "markets", markets.stream().map(Market::code).toList()));

        ctx.emit("stage", "Pricing in " + markets.size() + " countries in parallel");
        CompletableFuture<FxService.Rates> rates = CompletableFuture.supplyAsync(() -> {
            try (ScriptRunner runner = runners.open("fx")) {
                return fx.fetch(runner, home, ctx.forceSample);
            }
        }, workers);
        Map<Market, CompletableFuture<List<DeskPick>>> futures = new LinkedHashMap<>();
        for (Market market : markets) {
            futures.put(market, CompletableFuture.supplyAsync(() -> runDesk(ctx, market, routes, trip.adults()), workers));
        }
        Map<Market, List<DeskPick>> picks = new LinkedHashMap<>();
        long deadline = System.nanoTime() + props.runTimeout().toNanos();
        futures.forEach((market, future) -> {
            try {
                picks.put(market, future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            } catch (Exception e) {
                future.cancel(true);
                ctx.warnings.add("The " + market.code() + " desk did not finish: " + rootMessage(e));
                ctx.emit("desk", Map.of("market", market.code(), "status", "failed"));
            }
        });

        if (ctx.stopsLimitHidResults.get()) {
            ctx.warnings.add("Some searches found no flights that are " + prefs.stopsLabel()
                    + ", so some ways of buying this trip are missing. Allow more stops to see them.");
        }

        ctx.emit("stage", "Comparing options");
        List<Option> options = calculator.build(ctx, routes, markets, picks, rates.join());

        ctx.emit("stage", "Writing the recommendation");
        Advice advice = advisor.advise(ctx, options, home);

        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("searchesUsed", ctx.searchesUsed());
        usage.put("searchBudget", props.maxSearchesPerRun());
        usage.put("cacheHits", ctx.cacheHits.get());
        usage.put("quotesInLedger", ctx.ledger.size());
        usage.put("promptTokens", ctx.agentStats.stream().mapToInt(a -> a.promptTokens()).sum());
        usage.put("completionTokens", ctx.agentStats.stream().mapToInt(a -> a.completionTokens()).sum());
        usage.put("executor", props.useDaytona() ? "daytona" : "local");
        usage.put("fxSource", rates.join().source());
        usage.put("mainModel", loop.mainModelName());
        usage.put("deskModel", loop.deskModelName());
        return new RunResult(new FareReport(trip, home, props.sampleData() || ctx.forceSample, options, advice,
                List.copyOf(ctx.agentStats), usage, List.copyOf(ctx.warnings)), Map.copyOf(ctx.ledger), rates.join());
    }

    private List<DeskPick> runDesk(RunContext ctx, Market market, List<Route> routes, int adults) {
        try {
            deskSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        try (ScriptRunner runner = runners.open("desk-" + market.code())) {
            ctx.emit("desk", Map.of("market", market.code(), "status", "running", "sandbox", runner.id()));
            List<DeskPick> picks = desk.price(ctx, runner, market, routes, adults);
            ctx.emit("desk", Map.of("market", market.code(), "status", "done", "sandbox", runner.id()));
            return picks;
        } finally {
            deskSlots.release();
        }
    }

    public static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }
}
