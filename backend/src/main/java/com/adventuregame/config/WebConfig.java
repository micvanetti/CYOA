package com.adventuregame.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Puts the rate limits in front of the POST requests that cost money or can be abused:
 * the ones that call OpenAI (own allowance), and the cheap ones that create games or saves (a second allowance).
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final AppProperties.RateLimit config;
    private final RateLimiter paid;
    private final RateLimiter light;

    public WebConfig(AppProperties props) {
        this.config = props.rateLimit();
        this.paid = new RateLimiter(config.perClient(), config.global(), config.window());
        this.light = new RateLimiter(config.lightPerClient(), config.lightGlobal(), config.window());
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (!config.enabled()) return;
        registry.addInterceptor(limit(paid)).addPathPatterns(
                "/api/games", "/api/games/*/difficulty", "/api/games/*/retry-generation");
        registry.addInterceptor(limit(light)).addPathPatterns(
                "/api/library/*/games", "/api/games/*/resume-code", "/api/games/resume");
    }

    private static HandlerInterceptor limit(RateLimiter limiter) {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!"POST".equals(request.getMethod())) return true;
                // Behind a load balancer set server.forward-headers-strategy so this is the player's address.
                long wait = limiter.tryAcquire(request.getRemoteAddr());
                if (wait == 0) return true;
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(wait));
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "Too many requests. Please try again in " + (wait < 90 ? wait + " seconds." : (wait + 59) / 60 + " minutes."));
            }
        };
    }
}
