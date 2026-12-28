package com.jade.authservice.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * Applies the REAL production Flyway migrations (classpath:db/migration) to a real MySQL 8.4
 * container. No password, hash or credentialed URL is printed or hard-coded here: the seeded hash is
 * read from the V2 resource at runtime and only ever compared, never logged.
 */
class AuthMigrationMySqlIT {

    private static final String ADMIN = "admin@marketplace.local";
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();
    private static final Pattern BCRYPT = Pattern.compile("^\\$2[aby]\\$\\d\\d\\$.{53}$");

    // ---------- helpers ----------

    private static final class Db {
        final String name = OwnedMySqlContainer.newDatabase();
        final String url = OwnedMySqlContainer.urlFor(name);

        Db() {
            OwnedMySqlContainer.verifyBeforeMigration(url, OwnedMySqlContainer.USER, name);
        }

        Flyway flyway(String target) {
            var cfg = Flyway.configure()
                    .dataSource(url, OwnedMySqlContainer.USER, OwnedMySqlContainer.password())
                    .locations("classpath:db/migration")
                    .cleanDisabled(true);
            if (target != null) {
                cfg.target(target);
            }
            return cfg.load();
        }

        Connection open() throws SQLException {
            return DriverManager.getConnection(url, OwnedMySqlContainer.USER, OwnedMySqlContainer.password());
        }

        String scalar(String sql, Object... args) throws SQLException {
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        void update(String sql, Object... args) throws SQLException {
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                ps.executeUpdate();
            }
        }

        Set<String> roles(String email) throws SQLException {
            Set<String> out = new TreeSet<>();
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                    "SELECT ur.role FROM user_roles ur JOIN users u ON u.id = ur.user_id WHERE u.email = ?")) {
                ps.setString(1, email);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            return out;
        }

        Set<String> tables() throws SQLException {
            Set<String> out = new TreeSet<>();
            try (Connection c = open(); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE()")) {
                while (rs.next()) {
                    out.add(rs.getString(1).toLowerCase());
                }
            }
            return out;
        }

        List<String> history() throws SQLException {
            List<String> out = new ArrayList<>();
            try (Connection c = open(); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT installed_rank, version, description, type, checksum, "
                            + "success FROM flyway_schema_history ORDER BY installed_rank")) {
                while (rs.next()) {
                    out.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4)
                            + "|" + rs.getString(5) + "|" + rs.getBoolean(6));
                }
            }
            return out;
        }

        String adminPassword() throws SQLException {
            return scalar("SELECT password FROM users WHERE email = ?", ADMIN);
        }
    }

    /** Seed hash as shipped in V2, read at runtime from the migration resource (never printed). */
    private static String seededHash() throws Exception {
        String sql = new String(new ClassPathResource("db/migration/V2__seed_admin_user.sql")
                .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("'(\\$2[aby]\\$\\d\\d\\$[^']{53})'").matcher(sql);
        assertTrue(m.find(), "V2 resource must contain a BCrypt-format seed value");
        return m.group(1);
    }

    private static boolean isBcrypt(String s) {
        return s != null && BCRYPT.matcher(s).matches();
    }

    private static String syntheticPassword() {
        return "syn-" + UUID.randomUUID();
    }

    // ---------- A: fresh database ----------

    @Test
    void a_freshDatabase_appliesAllMigrations_andDefaultAdminCredentialIsNeutralised() throws Exception {
        Db db = new Db();
        MigrateResult r = db.flyway(null).migrate();
        assertTrue(r.success);
        assertEquals(3, r.migrationsExecuted);

        // Flyway history
        MigrationInfo[] applied = db.flyway(null).info().applied();
        assertEquals(3, applied.length);
        assertEquals("1", applied[0].getVersion().getVersion());
        assertEquals("2", applied[1].getVersion().getVersion());
        assertEquals("3", applied[2].getVersion().getVersion());
        for (MigrationInfo i : applied) {
            assertEquals(MigrationState.SUCCESS, i.getState());
        }
        assertEquals(3, db.history().size());
        assertTrue(db.history().stream().allMatch(h -> h.endsWith("|true")));

        // schema
        assertTrue(db.tables().containsAll(Set.of("users", "user_roles", "flyway_schema_history")));

        // seeded account + roles
        assertEquals("1", db.scalar("SELECT COUNT(*) FROM users WHERE email = ?", ADMIN));
        assertEquals(Set.of("ADMIN", "BUYER"), db.roles(ADMIN));

        // default credential neutralised (DB-level)
        String stored = db.adminPassword();
        assertFalse(isBcrypt(stored), "stored admin value must no longer be a BCrypt hash");
        assertFalse(stored.equals(seededHash()), "stored admin value must differ from the V2 seed");
        for (String guess : List.of("password", "admin", "changeme", "Admin123!", syntheticPassword())) {
            assertFalse(ENCODER.matches(guess, stored), "no candidate may match the disabled value");
        }
    }

    // ---------- B: V2 then V3 ----------

    @Test
    void b_migrateToV2_thenV3_neutralisesUntouchedSeed() throws Exception {
        Db db = new Db();
        MigrateResult r = db.flyway("2").migrate();
        assertEquals(2, r.migrationsExecuted);
        assertEquals("2", db.flyway(null).info().current().getVersion().getVersion());
        assertEquals(1, db.flyway(null).info().pending().length);

        assertEquals("1", db.scalar("SELECT COUNT(*) FROM users WHERE email = ?", ADMIN));
        assertEquals(seededHash(), db.adminPassword(), "before V3 the seed must be present unchanged");
        assertTrue(isBcrypt(db.adminPassword()));

        MigrateResult r3 = db.flyway(null).migrate();
        assertEquals(1, r3.migrationsExecuted);
        assertEquals(3, db.history().size());
        assertFalse(isBcrypt(db.adminPassword()));
        assertFalse(seededHash().equals(db.adminPassword()));
        assertEquals(Set.of("ADMIN", "BUYER"), db.roles(ADMIN));
    }

    // ---------- C: operator already changed admin password ----------

    @Test
    void c_changedAdminPassword_isPreservedByV3() throws Exception {
        Db db = new Db();
        db.flyway("2").migrate();
        String synthetic = syntheticPassword();
        String hash = ENCODER.encode(synthetic);
        db.update("UPDATE users SET password = ? WHERE email = ?", hash, ADMIN);

        db.flyway(null).migrate();

        assertEquals(hash, db.adminPassword(), "V3 must not touch an already-changed password");
        assertTrue(ENCODER.matches(synthetic, db.adminPassword()));
        assertEquals(Set.of("ADMIN", "BUYER"), db.roles(ADMIN));
    }

    // ---------- D: unrelated users ----------

    @Test
    void d_unrelatedUsersAndRoles_areUnchangedByV3() throws Exception {
        Db db = new Db();
        db.flyway("2").migrate();
        String email = "synthetic-" + UUID.randomUUID() + "@example.test";
        String hash = ENCODER.encode(syntheticPassword());
        db.update("INSERT INTO users (email, password, first_name, last_name, created_at) "
                + "VALUES (?, ?, 'Syn', 'Thetic', CURRENT_TIMESTAMP)", email, hash);
        db.update("INSERT INTO user_roles (user_id, role) SELECT id, 'SELLER' FROM users WHERE email = ?", email);

        // a different account that happens to carry the seeded hash must also be left alone
        String lookalike = "lookalike-" + UUID.randomUUID() + "@example.test";
        db.update("INSERT INTO users (email, password, first_name, last_name, created_at) "
                + "VALUES (?, ?, 'Look', 'Alike', CURRENT_TIMESTAMP)", lookalike, seededHash());

        db.flyway(null).migrate();

        assertEquals(hash, db.scalar("SELECT password FROM users WHERE email = ?", email));
        assertEquals(Set.of("SELLER"), db.roles(email));
        assertEquals(seededHash(), db.scalar("SELECT password FROM users WHERE email = ?", lookalike));
        assertEquals("3", db.scalar("SELECT COUNT(*) FROM users"));
        assertFalse(isBcrypt(db.adminPassword()));
    }

    // ---------- E: repeatability ----------

    @Test
    void e_rerun_isNoOp_viaFlywayTracking_whileSqlIdempotencyDiffersPerScript() throws Exception {
        Db db = new Db();
        db.flyway(null).migrate();
        List<String> before = db.history();
        String adminBefore = db.adminPassword();

        MigrateResult again = db.flyway(null).migrate();
        assertTrue(again.success);
        assertEquals(0, again.migrationsExecuted);
        assertEquals(0, db.flyway(null).info().pending().length);
        assertEquals(before, db.history(), "history rows and checksums must be unchanged");
        db.flyway(null).validate();

        // SQL-level idempotency, executed outside Flyway on the already-migrated database
        try (Connection c = db.open()) {
            // V1 is NOT idempotent: only Flyway's tracking prevents re-application
            assertThrows(Exception.class, () -> ScriptUtils.executeSqlScript(c,
                    new EncodedResource(new ClassPathResource("db/migration/V1__create_users.sql"))));
            // V2 uses NOT EXISTS guards: re-running adds nothing
            ScriptUtils.executeSqlScript(c, new ClassPathResource("db/migration/V2__seed_admin_user.sql"));
            // V3 is conditional on the seed hash: re-running changes nothing
            ScriptUtils.executeSqlScript(c,
                    new ClassPathResource("db/migration/V3__disable_seeded_admin_default_credential.sql"));
        }
        assertEquals("1", db.scalar("SELECT COUNT(*) FROM users WHERE email = ?", ADMIN));
        assertEquals(Set.of("ADMIN", "BUYER"), db.roles(ADMIN));
        assertEquals("2", db.scalar("SELECT COUNT(*) FROM user_roles"));
        assertEquals(adminBefore, db.adminPassword());
    }
}
