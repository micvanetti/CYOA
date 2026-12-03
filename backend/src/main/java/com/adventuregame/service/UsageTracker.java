package com.adventuregame.service;

import com.adventuregame.config.AppProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Counts every OpenAI call that returned a response, per day and model, in the api_usage table.
 * Cost is worked out when the report is read, from the token counts and the prices in application.yml,
 * so correcting a price also corrects the history.
 */
@Service
public class UsageTracker {
    private static final Logger log = LoggerFactory.getLogger(UsageTracker.class);

    public record Row(LocalDate day, String model, long calls, long inputTokens, long outputTokens, Double costUsd) { }

    /** costUsd covers only the models that have a price; unpricedModels lists the ones that do not. */
    public record Report(int days, long calls, long inputTokens, long outputTokens, double costUsd,
                         List<String> unpricedModels, List<Row> rows) { }

    private final JdbcClient db;
    private final AppProperties.Usage config;

    public UsageTracker(JdbcClient db, AppProperties props) {
        this.db = db;
        this.config = props.usage();
    }

    /** Never throws: a broken usage table must not break story generation. */
    public void record(String model, long inputTokens, long outputTokens) {
        try {
            db.sql("""
                    INSERT INTO api_usage (day, model, calls, input_tokens, output_tokens)
                    VALUES ((now() AT TIME ZONE 'UTC')::date, :model, 1, :input, :output)
                    ON CONFLICT (day, model) DO UPDATE SET calls = api_usage.calls + 1,
                        input_tokens = api_usage.input_tokens + :input,
                        output_tokens = api_usage.output_tokens + :output""")
                    .param("model", model).param("input", inputTokens).param("output", outputTokens).update();
        } catch (DataAccessException exception) {
            log.warn("Could not record OpenAI usage: {}", exception.getMessage());
        }
    }

    /** The last {@code days} days including today, newest first. */
    public Report report(int days) {
        int span = Math.max(1, Math.min(days, 365));
        List<Row> rows = db.sql("""
                        SELECT day, model, calls, input_tokens, output_tokens FROM api_usage
                        WHERE day > (now() AT TIME ZONE 'UTC')::date - :span
                        ORDER BY day DESC, model""")
                .param("span", span)
                .query((rs, n) -> {
                    String model = rs.getString("model");
                    long in = rs.getLong("input_tokens"), out = rs.getLong("output_tokens");
                    return new Row(rs.getObject("day", LocalDate.class), model, rs.getLong("calls"), in, out, cost(model, in, out));
                }).list();

        long calls = 0, in = 0, out = 0;
        double cost = 0;
        List<String> unpriced = new ArrayList<>();
        for (Row row : rows) {
            calls += row.calls();
            in += row.inputTokens();
            out += row.outputTokens();
            if (row.costUsd() != null) cost += row.costUsd();
            else if (!unpriced.contains(row.model())) unpriced.add(row.model());
        }
        return new Report(span, calls, in, out, round(cost), unpriced, rows);
    }

    private Double cost(String model, long inputTokens, long outputTokens) {
        AppProperties.Price price = config.prices().get(model);
        if (price == null) return null;
        return round(inputTokens / 1_000_000.0 * price.inputPerMillion() + outputTokens / 1_000_000.0 * price.outputPerMillion());
    }

    private static double round(double dollars) { return Math.round(dollars * 10_000) / 10_000.0; }
}
