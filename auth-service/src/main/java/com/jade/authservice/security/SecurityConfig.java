package com.jade.authservice.security;

import org.springframework.context.annotation.Bean;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import com.jade.internalauth.InternalAuthorization;
import com.jade.internalauth.InternalServiceAuthenticationFilter;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Main Spring Security configuration
 *
 * Defines:
 * - which endpoints are public
 * - which endpoints require authentication
 * - password hashing strategy
 * - JWT filter registration
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    // JWTFilter checks JWT token from incoming request
    private final JwtFilter jwtFilter;
    private final InternalServiceAuthenticationFilter internalAuthFilter;

    // constructor
    public SecurityConfig(JwtFilter jwtFilter, InternalServiceAuthenticationFilter internalAuthFilter) {
        this.jwtFilter = jwtFilter;
        this.internalAuthFilter = internalAuthFilter;
    }

    /**
     * Get Spring's configured Authentication Manager
     * For example, to check password and email
     */
    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config)
            throws Exception {
        return config.getAuthenticationManager();
    }

    /**
     * Creates a password hash tool
     * Use:
     * - when register new user
     * - when validate password
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    // No explicit AuthenticationProvider bean: Spring builds the DaoAuthenticationProvider itself from the
    // single UserDetailsService and PasswordEncoder beans (an extra provider bean makes Spring Security
    // warn that the UserDetailsService is ignored).

    /**
     * Spring Security filter chain
     * Every request go throught a security filter chain: request -> filter 1 ->
     * filter 2 -> ... -> controller
     * Defines how requests are secured
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        // start configuring HTTP security
        return http
                // disables CSFR protection since JWT APIs don't need browser cookies for auth
                .csrf(csrf -> csrf.disable())
                // enables CORS handling so frontend can call backend from another port
                .cors(cors -> {
                })
                // since JWT already carries auth proof so no need to create login session
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // answer 401 (not 403) when no valid credentials were presented
                .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                // define which requests to authorize
                .authorizeHttpRequests(auth -> auth
                        // let the container's error dispatch render the original status (401/403/404) instead of re-authenticating it
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/health", "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/info", "/graphql", "/graphiql")
                        .permitAll()
                        .requestMatchers("/internal/**").access(InternalAuthorization.requireVerifiedService())
                        .anyRequest().authenticated())
                // make sure JWT Filter runs before built-in UsernamePasswordAuthentication
                // Fitler
                // JWT filter: validates token, authenticates user, sets Security Context
                // by the time it reaches UsernamePasswordAuthentication Fitler, token is
                // already validated so skip this part
                // we don't want JWT filter happens to late
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                // verify the calling service on /internal/** after the end-user JWT is read
                .addFilterAfter(internalAuthFilter, UsernamePasswordAuthenticationFilter.class)
                // finish and build Spring Security chain
                .build();
    }

}