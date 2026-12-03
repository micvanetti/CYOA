package com.adventuregame.controller;

import com.adventuregame.config.AppProperties;
import com.adventuregame.service.UsageTracker;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** For the owner only: what the OpenAI calls have cost. Switched off (404) until app.usage.admin-token is set. */
@RestController
@RequestMapping("/api/admin")
public class AdminController {
    private final UsageTracker usage;
    private final byte[] token;

    public AdminController(UsageTracker usage, AppProperties props) {
        this.usage = usage;
        this.token = props.usage().adminToken().getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/usage")
    public UsageTracker.Report usage(@RequestHeader(value = "X-Admin-Token", required = false) String given,
                                     @RequestParam(defaultValue = "30") int days) {
        if (token.length == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (given == null || !MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing or wrong admin token.");
        }
        return usage.report(days);
    }
}
