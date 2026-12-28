package com.jade.internalauth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The application must refuse to start with missing or unsafe internal-auth configuration. Synthetic keys only. */
class InternalAuthAutoConfigurationTest {

    static final String JWT = "jwt.secret=test-only-synthetic-user-jwt-secret-0123456789";
    static final String KEY = "test-only-synthetic-internal-key-0123456789abcdef";

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(InternalAuthAutoConfiguration.class));

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage();
    }

    @Test
    void startsWithCompleteConfiguration() {
        runner.withPropertyValues(JWT, "internal-auth.service-name=inventory-service",
                "internal-auth.callers.order-service=" + KEY)
                .run(ctx -> {
                    assertNotNull(ctx.getBean(InternalServiceTokens.class));
                    assertNotNull(ctx.getBean(InternalServiceAuthenticationFilter.class));
                });
    }

    @Test
    void callerServiceWithoutSigningKeyDoesNotStart() {
        runner.withPropertyValues(JWT, "internal-auth.service-name=order-service",
                "internal-auth.require-signing-key=true", "internal-auth.signing-key=")
                .run(ctx -> {
                    assertTrue(ctx.getStartupFailure() != null);
                    assertTrue(rootMessage(ctx.getStartupFailure()).contains("INTERNAL_AUTH_SIGNING_KEY"));
                });
    }

    @Test
    void declaredCallerWithoutKeyDoesNotStart() {
        runner.withPropertyValues(JWT, "internal-auth.service-name=inventory-service",
                "internal-auth.callers.order-service=")
                .run(ctx -> assertTrue(ctx.getStartupFailure() != null));
    }

    @Test
    void missingServiceNameDoesNotStart() {
        runner.withPropertyValues(JWT, "internal-auth.callers.order-service=" + KEY)
                .run(ctx -> assertTrue(ctx.getStartupFailure() != null));
    }

    @Test
    void keyEqualToTheEndUserJwtSecretDoesNotStart() {
        runner.withPropertyValues(JWT, "internal-auth.service-name=order-service",
                "internal-auth.signing-key=test-only-synthetic-user-jwt-secret-0123456789")
                .run(ctx -> assertTrue(ctx.getStartupFailure() != null));
    }

    @Test
    void unreasonableTokenLifetimeDoesNotStart() {
        runner.withPropertyValues(JWT, "internal-auth.service-name=order-service",
                "internal-auth.signing-key=" + KEY, "internal-auth.token-ttl-seconds=86400")
                .run(ctx -> assertTrue(ctx.getStartupFailure() != null));
    }

    @Test
    void theFilterIsNotRegisteredAsAPlainServletFilter() {
        runner.withPropertyValues(JWT, "internal-auth.service-name=inventory-service",
                "internal-auth.callers.order-service=" + KEY)
                .run(ctx -> {
                    var registration = ctx.getBean(org.springframework.boot.web.servlet.FilterRegistrationBean.class);
                    assertEquals(false, registration.isEnabled());
                });
    }
}
