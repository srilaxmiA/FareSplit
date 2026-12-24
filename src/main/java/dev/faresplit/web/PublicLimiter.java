package dev.faresplit.web;

import dev.faresplit.FareSplitProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Protects the flight-search quota when the app is shared through a public link.
 * A request counts as public when a tunnel or proxy added a forwarding header; requests made
 * directly on this machine (the presenter) are never limited.
 */
@Component
public class PublicLimiter {

    public static final String RUN_LIMIT_MESSAGE =
            "You have reached the limit of runs for this public demo. Try again in an hour.";

    public record Decision(boolean allowed, boolean forceSample) {}

    private static final Duration WINDOW = Duration.ofHours(1);

    private final FareSplitProperties.PublicLimit limit;
    private final boolean liveFares;
    private final Map<String, Deque<Instant>> runs = new ConcurrentHashMap<>();
    private final Map<String, Deque<Instant>> ticketReads = new ConcurrentHashMap<>();
    private final AtomicInteger liveRunsLeft;

    public PublicLimiter(FareSplitProperties props) {
        this.limit = props.publicLimit();
        this.liveFares = !props.sampleData();
        this.liveRunsLeft = new AtomicInteger(limit == null ? Integer.MAX_VALUE : limit.liveRuns());
    }

    /** Call once when a trip run starts. Says whether it may run, and whether it must use sample fares. */
    public Decision startRun(HttpServletRequest request) {
        String visitor = visitor(request);
        if (visitor == null || limit == null) return new Decision(true, false);
        if (!take(runs, visitor, limit.runsPerVisitorPerHour())) return new Decision(false, false);
        boolean live = liveFares && liveRunsLeft.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0;
        return new Decision(true, liveFares && !live);
    }

    public boolean allowTicketRead(HttpServletRequest request) {
        String visitor = visitor(request);
        if (visitor == null || limit == null) return true;
        return take(ticketReads, visitor, limit.ticketReadsPerVisitorPerHour());
    }

    /** The visitor's address as reported by the tunnel or proxy, or null for a direct (local) request. */
    static String visitor(HttpServletRequest request) {
        String ip = request.getHeader("CF-Connecting-IP");
        if (ip == null || ip.isBlank()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) ip = forwarded.split(",")[0];
        }
        return ip == null || ip.isBlank() ? null : ip.strip();
    }

    private static boolean take(Map<String, Deque<Instant>> log, String visitor, int max) {
        Instant now = Instant.now();
        Deque<Instant> times = log.computeIfAbsent(visitor, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && times.peekFirst().isBefore(now.minus(WINDOW))) times.pollFirst();
            if (times.size() >= max) return false;
            times.addLast(now);
            return true;
        }
    }
}
