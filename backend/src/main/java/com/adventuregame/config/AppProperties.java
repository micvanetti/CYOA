package com.adventuregame.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Typed view of the "app.*" section of application.yml. Every value has a default,
 * so the app still starts with the minimal config you had before.
 */
@ConfigurationProperties(prefix = "app")
public record AppProperties(@DefaultValue Cors cors, @DefaultValue OpenAi openai, @DefaultValue Game game,
                            @DefaultValue Library library, @DefaultValue Ollama ollama) {

    /** Folder with ready-made book files (.json). Relative paths are relative to where the backend is started. */
    /** Local Ollama server used to write each library book's description and genre. */
    public record Ollama(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("http://localhost:11434") String url,
            @DefaultValue("gemma3:1b") String model,
            @DefaultValue("90s") Duration timeout) { }

    public record Library(@DefaultValue("library") String directory) { }

    public record Cors(@DefaultValue("http://localhost:4201") List<String> allowedOrigins) { }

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
            @DefaultValue("2") int openingPoolSize,
            @DefaultValue("false") boolean warmOnStartup,
            @DefaultValue("30m") Duration sessionTtl,
            @DefaultValue("90d") Duration savedGameTtl) { }
}