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

/** Puts the rate limit in front of the three requests that make the backend call OpenAI. */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final AppProperties.RateLimit config;
    private final RateLimiter limiter;

    public WebConfig(AppProperties props) {
        this.config = props.rateLimit();
        this.limiter = new RateLimiter(config);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (!config.enabled()) return;
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!"POST".equals(request.getMethod())) return true;
                // Behind a load balancer set server.forward-headers-strategy so this is the player's address.
                long wait = limiter.tryAcquire(request.getRemoteAddr());
                if (wait == 0) return true;
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(wait));
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "Too many stories were started. Please try again in " + (wait < 90 ? wait + " seconds." : (wait + 59) / 60 + " minutes."));
            }
        }).addPathPatterns("/api/games", "/api/games/*/difficulty", "/api/games/*/retry-generation");
    }
}
