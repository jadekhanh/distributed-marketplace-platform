package com.jade.authservice.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;

import com.jade.authservice.security.AuthService;
import com.jade.authservice.security.LoginRequest;
import com.jade.authservice.user.LoginResponse;
import com.jade.authservice.user.Role;
import com.jade.authservice.user.User;
import com.jade.authservice.user.UserRepository;

/**
 * Boots the real auth-service context against the migrated MySQL schema with
 * spring.jpa.hibernate.ddl-auto=validate (no create/update): a mapping/schema mismatch fails the
 * context. Also exercises the real login service (AuthService.login) for a synthetic user.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ContextConfiguration(initializers = MySqlIsolatedInitializer.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuthHibernateValidationMySqlIT {

    @Autowired Flyway flyway;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired AuthService authService;
    @Autowired org.springframework.core.env.Environment env;

    @Test
    void f_contextStartsWithHibernateValidate_afterRealFlywayMigrations() {
        assertEquals("validate", env.getProperty("spring.jpa.hibernate.ddl-auto"));
        assertEquals(3, flyway.info().applied().length);
        assertEquals(0, flyway.info().pending().length);
        assertEquals("3", flyway.info().current().getVersion().getVersion());
    }

    @Test
    void f_jpaReadsSeededAdminWithRoles_andDisabledDefaultCredentialCannotLogIn() {
        User admin = users.findByEmail("admin@marketplace.local").orElseThrow();
        Set<Role> roles = admin.getRoles();
        assertEquals(Set.of(Role.ADMIN, Role.BUYER), roles);
        assertFalse(admin.getPassword().startsWith("$2"), "stored value must not be a BCrypt hash after V3");

        // Login service: only DB-level proof exists for the historical default password (it is
        // deliberately not reproduced in source). Here: arbitrary candidates are rejected.
        for (String guess : new String[] { "password123", "admin12345", "Admin123!" }) {
            assertThrows(BadCredentialsException.class,
                    () -> authService.login(new LoginRequest("admin@marketplace.local", guess)));
        }
    }

    @Test
    void f_realLoginServiceAuthenticatesSyntheticUserAgainstMigratedSchema() {
        String email = "synthetic-" + UUID.randomUUID() + "@example.test";
        String pw = "syn-" + UUID.randomUUID();
        User u = new User(email, encoder.encode(pw), "Syn", "Thetic", Set.of(Role.BUYER));
        users.save(u);

        LoginResponse ok = authService.login(new LoginRequest(email, pw));
        assertNotNull(ok.token());
        assertEquals(email, ok.email());
        assertTrue(ok.roles().stream().map(Role::name).collect(Collectors.toSet()).contains("BUYER"));
        assertThrows(BadCredentialsException.class,
                () -> authService.login(new LoginRequest(email, pw + "-wrong")));
    }
}
