package com.jade.internalauth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

@AutoConfiguration
@EnableConfigurationProperties(InternalAuthProperties.class)
public class InternalAuthAutoConfiguration {

    @Bean
    InternalServiceTokens internalServiceTokens(InternalAuthProperties properties,
            @Value("${jwt.secret:}") String userJwtSecret) {
        return new InternalServiceTokens(properties, userJwtSecret);
    }

    @Bean
    InternalServiceAuthenticationFilter internalServiceAuthenticationFilter(InternalServiceTokens tokens) {
        return new InternalServiceAuthenticationFilter(tokens);
    }

    /** The filter runs inside the Spring Security chain only, not as a second servlet filter. */
    @Bean
    FilterRegistrationBean<InternalServiceAuthenticationFilter> internalServiceAuthenticationFilterRegistration(
            InternalServiceAuthenticationFilter filter) {
        FilterRegistrationBean<InternalServiceAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
