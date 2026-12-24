package dev.faresplit.agents;

import dev.faresplit.agent.AgentLoop;
import dev.faresplit.agent.Json;
import dev.faresplit.agent.RunContext;
import dev.faresplit.flights.Airports;
import dev.faresplit.flights.TripPlanner;
import dev.faresplit.model.Models.AgentStats;
import dev.faresplit.model.Models.Stop;
import dev.faresplit.model.Models.TripRequest;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Agent 1: turns the traveller's sentence into a TripRequest. Its output is checked by code; a bad
 * answer goes back with the exact problems, in a fresh context, at most twice (evaluator-optimizer).
 */
@Component
public class IntakeAgent {

    private static final String SYSTEM = """
            You convert a traveller's request into a trip. Today is %s.
            Use the lookupAirport tool for every city. Only use airport codes that the tool returned.
            Never invent a code, a date or a number of nights. If the request does not give something, use:
            adults 1, 3 nights per stop, allowReorder false. If no date is given, use a date 60 days from today.
            Set allowReorder to true only if the traveller says the order of cities is flexible.
            If the traveller gives the date they leave a city (for example a return date) instead of a number
            of nights, do not count the nights yourself: copy that date into the stop's "leaveDate" and set
            its nights to 0. Code works out the nights. Otherwise leave leaveDate null.
            Reply with JSON only, in exactly this shape:
            {"origin":"SIN","stops":[{"airport":"NRT","nights":5,"leaveDate":null}],"startDate":"YYYY-MM-DD","adults":1,"allowReorder":false}
            """;

    /** What the model returns. Dates are turned into nights by code, because models miscount days. */
    record RawStop(String airport, int nights, LocalDate leaveDate) {}

    record RawTrip(String origin, List<RawStop> stops, LocalDate startDate, int adults, boolean allowReorder) {}

    static TripRequest toTrip(RawTrip raw) {
        if (raw == null) return null;
        List<Stop> stops = new java.util.ArrayList<>();
        LocalDate arrive = raw.startDate();
        for (RawStop s : raw.stops() == null ? List.<RawStop>of() : raw.stops()) {
            int nights = s.nights();
            if (s.leaveDate() != null && arrive != null) {
                nights = (int) java.time.temporal.ChronoUnit.DAYS.between(arrive, s.leaveDate());
            }
            stops.add(new Stop(s.airport(), nights));
            if (arrive != null) arrive = arrive.plusDays(nights);
        }
        return new TripRequest(raw.origin(), raw.stops() == null ? null : stops, raw.startDate(), raw.adults(),
                raw.allowReorder(), null, null);
    }

    private final AgentLoop loop;
    private final Airports airports;
    private final TripPlanner planner;

    public IntakeAgent(AgentLoop loop, Airports airports, TripPlanner planner) {
        this.loop = loop;
        this.airports = airports;
        this.planner = planner;
    }

    public class AirportTools {
        @Tool(description = "Find supported airports by city name or code. Returns 'CODE | city | country' lines.")
        public String lookupAirport(@ToolParam(description = "City name or airport code") String query) {
            var found = airports.search(query);
            return found.isEmpty() ? "NOT_SUPPORTED: no airport matches '" + query + "'"
                    : found.stream().map(a -> a.code() + " | " + a.city() + " | " + a.country())
                            .collect(Collectors.joining("\n"));
        }
    }

    public TripRequest parse(String request, RunContext ctx) {
        LocalDate today = LocalDate.now();
        String feedback = "";
        for (int attempt = 1; attempt <= 3; attempt++) {
            var result = loop.run(new AgentLoop.Spec("intake", SYSTEM.formatted(today), request + feedback,
                    List.of(new AirportTools())), ctx);
            TripRequest trip = toTrip(Json.parse(result.text(), RawTrip.class));
            List<String> problems = planner.validate(trip, today);
            ctx.agentStats.add(new AgentStats("intake#" + attempt, result.reason().name(), result.steps(),
                    result.toolCalls(), result.promptTokens(), result.completionTokens(), false));
            if (problems.isEmpty()) {
                return trip;
            }
            ctx.log("intake", "answer rejected by validator: " + problems);
            feedback = "\n\nYour previous answer was rejected: " + String.join("; ", problems) + ". Fix it.";
        }
        throw new IllegalArgumentException("Could not understand the trip. Name the cities, start date and nights per "
                + "city, using major airports.");
    }
}
