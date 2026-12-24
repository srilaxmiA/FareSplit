package dev.faresplit.agent;

import dev.faresplit.model.Models.AgentStats;
import dev.faresplit.model.Models.Quote;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** Shared state of one run: the search budget, the quote ledger and the event stream. No chat history. */
public class RunContext {

    private final AtomicInteger searchesLeft;
    private final int searchBudget;
    private final BiConsumer<String, Object> sink;

    /** Every price the app will ever show comes from here, written only by the flight-search skill. */
    public final Map<String, Quote> ledger = new ConcurrentHashMap<>();
    public final Map<String, Object> searchCache = new ConcurrentHashMap<>();
    public final List<AgentStats> agentStats = new CopyOnWriteArrayList<>();
    public final List<String> warnings = new CopyOnWriteArrayList<>();
    public final AtomicInteger cacheHits = new AtomicInteger();
    /** True when this run must use sample fares even though a flight API key is set (public demo limit reached). */
    public volatile boolean forceSample;
    /** The traveller's cabin and stops limit. Every flight search in the run uses them. */
    public volatile dev.faresplit.model.Models.TripPrefs prefs = dev.faresplit.model.Models.TripPrefs.DEFAULT;
    public final java.util.concurrent.atomic.AtomicBoolean stopsLimitHidResults = new java.util.concurrent.atomic.AtomicBoolean();

    public RunContext(int searchBudget, BiConsumer<String, Object> sink) {
        this.searchBudget = searchBudget;
        this.searchesLeft = new AtomicInteger(searchBudget);
        this.sink = sink;
    }

    public boolean takeSearch() {
        return searchesLeft.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0;
    }

    public int searchesUsed() {
        return searchBudget - searchesLeft.get();
    }

    public void emit(String type, Object data) {
        sink.accept(type, data);
    }

    public void log(String agent, String message) {
        sink.accept("log", Map.of("agent", agent, "message", message));
    }
}
