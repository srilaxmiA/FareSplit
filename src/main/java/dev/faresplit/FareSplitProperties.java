package dev.faresplit;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Every scaling and safety limit lives here, so it can be tuned without touching code. */
@ConfigurationProperties("faresplit")
public record FareSplitProperties(
        String executor,            // "daytona" = run skills in Daytona sandboxes, "local" = run them on this machine
        String serpapiKey,          // blank = sample data
        String fetch,               // "runner" = scripts call the flight and FX APIs themselves, "host" = the app fetches and the scripts parse
        String daytonaApiKey,
        int maxMarkets,             // how many country desks (sub-agents) per run
        int maxParallelDesks,       // how many desks (and sandboxes) run at the same time
        int maxSearchesPerRun,      // hard cap on flight searches per run (protects API quota)
        Duration searchCacheTtl,    // how long live search results are reused between runs; 0 = never
        double cardFxFeePercent,    // assumed card fee when paying in a foreign currency
        Duration runTimeout,
        PublicLimit publicLimit,    // limits for visitors who arrive through a public link (tunnel or proxy)
        DeskLlm deskLlm,
        VisionLlm visionLlm,        // model that reads ticket images (e.g. qwen3-vl-plus)            // optional second model for the country desks (e.g. Nosana)
        Agent agent) {

    public record DeskLlm(String baseUrl, String apiKey, String model) {
        public boolean configured() {
            return baseUrl != null && !baseUrl.isBlank() && apiKey != null && !apiKey.isBlank()
                    && model != null && !model.isBlank();
        }
    }

    public record PublicLimit(
            int runsPerVisitorPerHour,        // trip runs one visitor may start per hour
            int ticketReadsPerVisitorPerHour, // ticket images one visitor may upload per hour
            int liveRuns) {}                  // runs on live fares for all visitors together; after that, sample fares

    public record VisionLlm(String baseUrl, String apiKey, String model) {}

    public boolean deskLlmConfigured() {
        return deskLlm != null && deskLlm.configured();
    }

    public record Agent(
            int maxSteps,           // LLM turns per agent
            int maxToolCalls,       // tool calls per agent
            int maxTokens,          // prompt+completion tokens per agent
            Duration timeout,       // wall clock per agent
            int keepFullToolResults,// older tool results are shortened in the prompt
            int maxToolResultChars) {}

    public boolean sampleData() {
        return serpapiKey == null || serpapiKey.isBlank();
    }

    /** True when the app fetches live data and hands it to the scripts (for sandboxes without open internet). */
    public boolean fetchOnHost() {
        return "host".equalsIgnoreCase(fetch);
    }

    public boolean useDaytona() {
        return "daytona".equalsIgnoreCase(executor);
    }
}
