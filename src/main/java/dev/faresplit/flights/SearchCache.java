package dev.faresplit.flights;

import dev.faresplit.FareSplitProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/**
 * Keeps live flight-search results between runs, so the same search (country, currency, legs, dates,
 * travellers) costs one flight-API call per time-to-live instead of one per run. Entries are files in
 * .faresplit-cache/, so they also survive a restart. Sample fares are never stored here.
 */
@Component
public class SearchCache {

    public record Hit(String value, Duration age) {}

    private static final Path DIR = Path.of(".faresplit-cache");

    private final Duration ttl;

    public SearchCache(FareSplitProperties props) {
        this.ttl = props.searchCacheTtl() == null ? Duration.ZERO : props.searchCacheTtl();
    }

    public boolean enabled() {
        return ttl.isPositive();
    }

    /** The stored result for this search, or null when there is none or it is older than the time-to-live. */
    public Hit get(String key) {
        if (!enabled()) return null;
        try {
            Path file = file(key);
            if (!Files.isRegularFile(file)) return null;
            Duration age = Duration.between(Files.getLastModifiedTime(file).toInstant(), Instant.now());
            if (age.compareTo(ttl) > 0) {
                Files.deleteIfExists(file);
                return null;
            }
            return new Hit(Files.readString(file, StandardCharsets.UTF_8), age);
        } catch (Exception e) {
            return null; // a cache that cannot be read is the same as no cache
        }
    }

    public void put(String key, String value) {
        if (!enabled()) return;
        try {
            Files.createDirectories(DIR);
            Path file = file(key);
            Path tmp = Files.createTempFile(DIR, "tmp-", ".json");
            Files.writeString(tmp, value, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            // not being able to store a result must never fail a search
        }
    }

    private static Path file(String key) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        return DIR.resolve(HexFormat.of().formatHex(hash, 0, 16) + ".json");
    }
}
