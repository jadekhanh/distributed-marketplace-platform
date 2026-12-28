package com.jade.reviewservice.security;

import org.springframework.context.annotation.Bean;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Main Spring Security configuration for review-service
 * Defines which endpoints are public and registers JWT authentication
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtFilter jwtFilter;

    public SecurityConfig(JwtFilter jwtFilter) {
        this.jwtFilter = jwtFilter;
    }

    /**
     * Spring Security filter chain
     * Defines how incoming requests are secured
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        // start configuring HTTP security
        return http
                // disable CSRF because JWT APIs do not use browser cookies
                .csrf(csrf -> csrf.disable())
                // enable CORS so frontend can call this service from another port
                .cors(cors -> {
                })
                // use stateless sessions because JWT already carries auth proof
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // answer 401 (not 403) when no valid credentials were presented
                .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                // define which requests require authentication
                .authorizeHttpRequests(auth -> auth
                        // let the container's error dispatch render the original status (401/403/404) instead of re-authenticating it
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/health", "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/info", "/graphql", "/graphiql")
                        .permitAll()
                        .requestMatchers("/internal/**").denyAll()
                        .anyRequest().authenticated())
                // run JWT filter before Spring's username/password filter
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                // finish and build the security filter chain
                .build();
    }
}
