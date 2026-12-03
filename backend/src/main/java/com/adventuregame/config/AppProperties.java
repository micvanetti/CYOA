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
     * Limits on the requests that cost money (starting a generated story, choosing its difficulty, retrying it).
     * Each client address gets {@code perClient} of them per {@code window}, and everyone together gets {@code global}.
     */
    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("20") int perClient,
            @DefaultValue("300") int global,
            @DefaultValue("1h") Duration window) { }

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
            @DefaultValue("90d") Duration savedGameTtl) { }
}