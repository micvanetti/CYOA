package com.adventuregame.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Typed view of the "app.*" section of application.yml. Every value has a default,
 * so the app still starts with the minimal config you had before.
 */
@ConfigurationProperties(prefix = "app")
public record AppProperties(@DefaultValue OpenAi openai, @DefaultValue Game game,
                            @DefaultValue Library library, @DefaultValue RateLimit rateLimit) {

    /**
     * Limits per client address and {@code window}, plus one ceiling for everybody together.
     * Two groups: the requests that cost money (starting a generated story, choosing its difficulty, retrying it) and the
     * cheap ones that use no AI (starting a library book, creating a resume code, resuming) with the "light" limits.
     */
    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("20") int perClient,
            @DefaultValue("300") int global,
            @DefaultValue("1h") Duration window,
            @DefaultValue("30") int lightPerClient,
            @DefaultValue("1000") int lightGlobal) { }

    /** Folder with ready-made book files (.json). Relative paths are relative to where the backend is started. */
    public record Library(@DefaultValue("library") String directory) { }

    public record OpenAi(
            @DefaultValue("https://api.openai.com") String url,
            @DefaultValue("") String apiKey,
            @DefaultValue("gpt-6-luna") String openingModel,
            @DefaultValue("gpt-6-luna") String waveModel,
            @DefaultValue("10s") Duration connectTimeout,
            @DefaultValue("30s") Duration readTimeout,
            @DefaultValue("1") int maxRetries,
            @DefaultValue("8") int maxConcurrentCalls) { }

    public record Game(
            @DefaultValue("30m") Duration sessionTtl,
            @DefaultValue("90d") Duration savedGameTtl,
            @DefaultValue("50") int maxGames,
            @DefaultValue("5000") int maxSaves) { }
}