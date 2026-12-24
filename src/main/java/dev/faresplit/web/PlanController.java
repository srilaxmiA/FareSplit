package dev.faresplit.web;

import dev.faresplit.Orchestrator;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

@RestController
public class PlanController {

    private final Orchestrator orchestrator;

    private final JsonMapper json;

    private final dev.faresplit.agents.TicketReaderAgent ticketReader;

    private final PublicLimiter limiter;

    public PlanController(Orchestrator orchestrator, JsonMapper json, dev.faresplit.agents.TicketReaderAgent ticketReader,
            PublicLimiter limiter) {
        this.limiter = limiter;
        this.ticketReader = ticketReader;
        this.orchestrator = orchestrator;
        this.json = json;
    }

    /** cabin: economy (default), premium_economy or business. maxStops: 0 = direct only, 1, 2, or absent for any. */
    public record PlanRequest(String request, java.math.BigDecimal paidAmount, String paidCurrency, String cabin,
            Integer maxStops) {
        dev.faresplit.model.Models.TripPrefs prefs() {
            return dev.faresplit.model.Models.TripPrefs.of(cabin, maxStops);
        }
    }

    /** The traveller's own ticket price next to the cheapest option found. All of it is arithmetic in code. */
    public record TicketComparison(java.math.BigDecimal paidAmount, String paidCurrency, java.math.BigDecimal paidHome,
            String homeCurrency, java.math.BigDecimal cheapestHome, String cheapestStrategy,
            java.math.BigDecimal differenceHome, java.math.BigDecimal differencePercent) {}

    static TicketComparison compare(PlanRequest body, Orchestrator.RunResult run) {
        if (body.paidAmount() == null || body.paidAmount().signum() <= 0 || body.paidCurrency() == null
                || run.report().options().isEmpty()) {
            return null;
        }
        String currency = body.paidCurrency().strip().toUpperCase(java.util.Locale.ROOT);
        var rates = run.rates();
        java.math.BigDecimal paidHome;
        if (currency.equals(rates.base())) {
            paidHome = body.paidAmount().setScale(2, java.math.RoundingMode.HALF_UP);
        } else {
            java.math.BigDecimal rate = rates.perBase().get(currency);
            if (rate == null || rate.signum() <= 0) return null;
            paidHome = body.paidAmount().divide(rate, 2, java.math.RoundingMode.HALF_UP); // already paid: no card fee added
        }
        var cheapest = run.report().options().get(0);
        java.math.BigDecimal difference = paidHome.subtract(cheapest.totalHome());
        java.math.BigDecimal percent = difference.multiply(java.math.BigDecimal.valueOf(100))
                .divide(paidHome, 1, java.math.RoundingMode.HALF_UP);
        return new TicketComparison(body.paidAmount(), currency, paidHome, rates.base(), cheapest.totalHome(),
                cheapest.strategy(), difference, percent);
    }

    /** Reads an uploaded ticket image into a trip sentence and the price paid, for the traveller to confirm. */
    @PostMapping(path = "/api/ticket", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public org.springframework.http.ResponseEntity<Object> ticket(
            @org.springframework.web.bind.annotation.RequestParam("file") org.springframework.web.multipart.MultipartFile file,
            jakarta.servlet.http.HttpServletRequest http) {
        if (!limiter.allowTicketRead(http)) {
            return org.springframework.http.ResponseEntity.status(429)
                    .body(Map.of("error", "You have reached the ticket-upload limit for this demo. Try again in an hour."));
        }
        String type = file.getContentType() == null ? "" : file.getContentType();
        if (file.isEmpty() || !java.util.Set.of("image/png", "image/jpeg", "image/webp").contains(type)) {
            return org.springframework.http.ResponseEntity.badRequest()
                    .body(Map.of("error", "Upload one PNG, JPEG or WebP image of a ticket or booking."));
        }
        try {
            return org.springframework.http.ResponseEntity.ok(ticketReader.read(file.getBytes(), type));
        } catch (IllegalArgumentException e) {
            return org.springframework.http.ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            return org.springframework.http.ResponseEntity.status(502).body(Map.of("error", Orchestrator.rootMessage(e)));
        }
    }

    /** Streams progress events while the agents work, then one "result" (or "error") event. */
    @PostMapping(path = "/api/plan", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter plan(@RequestBody PlanRequest body, jakarta.servlet.http.HttpServletRequest http) {
        SseEmitter emitter = new SseEmitter(0L);
        PublicLimiter.Decision decision = limiter.startRun(http);
        Thread.ofVirtual().name("run").start(() -> {
            try {
                if (!decision.allowed()) {
                    send(emitter, "error", Map.of("message", PublicLimiter.RUN_LIMIT_MESSAGE));
                    emitter.complete();
                    return;
                }
                var run = orchestrator.runDetailed(body.request(), (type, data) -> send(emitter, type, data),
                        decision.forceSample(), body.prefs());
                var comparison = compare(body, run);
                if (comparison != null) send(emitter, "ticket", comparison);
                send(emitter, "result", run.report());
            } catch (Exception e) {
                send(emitter, "error", Map.of("message", e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            emitter.complete();
        });
        return emitter;
    }

    /**
     * Same run, but waits and returns the whole report as plain JSON. Meant for scripts and for
     * agent teams (for example Alook agents) that call FareSplit as a tool with curl.
     */
    @PostMapping(path = "/api/plan/sync", produces = MediaType.APPLICATION_JSON_VALUE)
    public org.springframework.http.ResponseEntity<Object> planSync(@RequestBody PlanRequest body,
            jakarta.servlet.http.HttpServletRequest http) {
        PublicLimiter.Decision decision = limiter.startRun(http);
        if (!decision.allowed()) {
            return org.springframework.http.ResponseEntity.status(429).body(Map.of("error", PublicLimiter.RUN_LIMIT_MESSAGE));
        }
        try {
            return org.springframework.http.ResponseEntity.ok(
                    orchestrator.runDetailed(body.request(), (type, data) -> {}, decision.forceSample(), body.prefs())
                            .report());
        } catch (IllegalArgumentException e) {
            return org.springframework.http.ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            return org.springframework.http.ResponseEntity.status(502).body(Map.of("error", Orchestrator.rootMessage(e)));
        }
    }

    private void send(SseEmitter emitter, String type, Object data) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name(type).data(json.writeValueAsString(data)));
            }
        } catch (Exception ignored) {
            // the browser went away; the run still finishes and cleans up its sandboxes
        }
    }
}
