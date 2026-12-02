package com.adventuregame.service;

import com.adventuregame.config.AppProperties;
import com.adventuregame.model.GameCatalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import static com.adventuregame.model.GameModels.Opening;

/**
 * Keeps a few ready-made openings per genre so starting a game does not wait for the LLM.
 * Openings do not depend on difficulty, so one pool per genre is enough.
 */
@Component
public class OpeningPool {
    private static final Logger log = LoggerFactory.getLogger(OpeningPool.class);

    private final OpenAiStoryGenerator generator;
    private final int target;
    private final boolean warmOnStartup;
    private final Map<String, Queue<Opening>> pools = new ConcurrentHashMap<>();
    private final Set<String> refilling = ConcurrentHashMap.newKeySet();

    public OpeningPool(OpenAiStoryGenerator generator, AppProperties props) {
        this.generator = generator;
        this.target = props.game().openingPoolSize();
        this.warmOnStartup = props.game().warmOnStartup();
    }

    /** Returns a pooled opening instantly, or generates one if the pool is empty. */
    public Opening take(String genre) {
        Opening cached = queue(genre).poll();
        refill(genre);
        return cached != null ? cached : generator.generateOpening(genre);
    }

    /** Tops the pool up in the background. Safe to call often: one refill per genre at a time, capped at the target. */
    public void refill(String genre) {
        if (target <= 0 || !refilling.add(genre)) return;
        Thread.ofVirtual().name("opening-pool-" + genre).start(() -> {
            try {
                Queue<Opening> pool = queue(genre);
                while (pool.size() < target) pool.add(generator.generateOpening(genre));
            } catch (Exception exception) {
                log.warn("Could not refill the opening pool for {}: {}", genre, exception.getMessage());
            } finally {
                refilling.remove(genre);
            }
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    void warmOnStartup() {
        if (warmOnStartup) GameCatalog.GENRES.forEach(this::refill);
    }

    private Queue<Opening> queue(String genre) {
        return pools.computeIfAbsent(genre, key -> new ConcurrentLinkedQueue<>());
    }
}