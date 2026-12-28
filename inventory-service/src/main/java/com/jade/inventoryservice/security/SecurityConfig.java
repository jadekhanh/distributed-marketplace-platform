package com.jade.inventoryservice.security;

import org.springframework.context.annotation.Bean;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Configuration;
import com.jade.internalauth.InternalAuthorization;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtFilter jwtFilter;
    private final InternalServiceAuthenticationFilter internalAuthFilter;

    public SecurityConfig(JwtFilter jwtFilter, InternalServiceAuthenticationFilter internalAuthFilter) {
        this.jwtFilter = jwtFilter;
        this.internalAuthFilter = internalAuthFilter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> {})
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // answer 401 (not 403) when no valid credentials were presented
                .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(auth -> auth
                        // let the container's error dispatch render the original status (401/403/404) instead of re-authenticating it
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/info").permitAll()
                        .requestMatchers("/internal/**").access(InternalAuthorization.requireVerifiedService())
                        .anyRequest().authenticated())
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                // verify the calling service on /internal/** after the end-user JWT is read
                .addFilterAfter(internalAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
