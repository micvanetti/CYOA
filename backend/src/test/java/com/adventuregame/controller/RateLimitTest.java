package com.adventuregame.controller;

import com.adventuregame.config.AppProperties;
import com.adventuregame.service.GameService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Two paid requests are allowed per client in this test; the third is refused with 429. */
@EnableConfigurationProperties(AppProperties.class)
@WebMvcTest(controllers = GameController.class, properties = {
        "app.rate-limit.per-client=2", "app.rate-limit.global=100", "app.rate-limit.window=1h",
        "app.rate-limit.light-per-client=1", "app.rate-limit.light-global=100"})
class RateLimitTest {
    @Autowired MockMvc mvc;
    @MockitoBean GameService games;

    @Test
    void thePaidEndpointsShareOneAllowanceAndReadsAreNeverLimited() throws Exception {
        when(games.start(anyString())).thenReturn(null);

        mvc.perform(post("/api/games").contentType(MediaType.APPLICATION_JSON).content("{\"genre\":\"Horror\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/games/abc/difficulty").contentType(MediaType.APPLICATION_JSON).content("{\"difficulty\":\"Easy\"}"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/games").contentType(MediaType.APPLICATION_JSON).content("{\"genre\":\"Horror\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
        mvc.perform(post("/api/games/abc/retry-generation")).andExpect(status().isTooManyRequests());

        mvc.perform(get("/api/games/abc")).andExpect(status().isOk());
        mvc.perform(post("/api/games/abc/choices").contentType(MediaType.APPLICATION_JSON).content("{\"choiceIndex\":0}"))
                .andExpect(status().isOk());
    }

    @Test
    void savingAndResumingShareTheirOwnSmallerAllowance() throws Exception {
        mvc.perform(post("/api/games/abc/resume-code")).andExpect(status().isOk());
        mvc.perform(post("/api/games/resume").contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"K7Q2M9XD\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }
}
