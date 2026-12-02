package com.adventuregame.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@EnableConfigurationProperties(AppProperties.class)
public class AppConfig {

    /** Replaces the @CrossOrigin annotation that used to sit on the controller. */
    @Bean
    WebMvcConfigurer corsConfigurer(AppProperties props) {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/api/**")
                        .allowedOrigins(props.cors().allowedOrigins().toArray(String[]::new))
                        // addMapping() only allows GET/HEAD/POST by default, so DELETE must be listed.
                        .allowedMethods("GET", "POST", "DELETE", "OPTIONS");
            }
        };
    }
}
