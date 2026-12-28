package com.jade.authservice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;

/**
 * Proves, against real MySQL 8.4 enforcement, that the least-privilege database identities created by
 * scripts/mysql/init-accounts.sh do what the design says and nothing more.
 *
 * The container is owned by this class (never reused, loopback-only port, memory capped, synthetic random
 * credentials generated per run) and is initialized through the SAME mechanism Docker Compose uses: the
 * script is copied into /docker-entrypoint-initdb.d/ of an empty data directory. All nine real service
 * migration sets are applied with the nine real migration accounts. No credential is printed or asserted
 * by value.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceDatabasePrivilegesMySqlIT {

    static final List<String> SERVICES = List.of("auth", "cart", "catalog", "inventory", "notification", "order",
            "payment", "review", "seller");
    private static final Path REPO = Path.of("..").toAbsolutePath().normalize();
    private static final Set<Integer> DENIED = Set.of(1044, 1045, 1142, 1227, 1370, 1410, 1419); // 1419: trigger/routine creation without SUPER while binlog is on
    private static final Set<String> RUNTIME = Set.of("SELECT", "INSERT", "UPDATE", "DELETE");
    private static final Set<String> MIGRATE = Set.of("SELECT", "INSERT", "UPDATE", "DELETE", "CREATE", "ALTER",
            "INDEX", "REFERENCES");

    private GenericContainer<?> mysql;
    private final String rootPassword = random();
    private final Map<String, String> passwords = new HashMap<>(); // env var name -> value (never printed)

    private static String random() {
        return UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
    }

    private static String upper(String svc) {
        return svc.toUpperCase();
    }

    static Stream<String> services() {
        return SERVICES.stream();
    }

    // ---- fixture -------------------------------------------------------------------------------------

    @BeforeAll
    void startFreshMySqlAndMigrate() throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("MYSQL_ROOT_PASSWORD", rootPassword);
        for (String s : SERVICES) {
            for (String k : List.of("APP", "MIGRATION")) {
                String var = "MYSQL_" + upper(s) + "_" + k + "_PASSWORD";
                passwords.put(var, random());
            }
        }
        env.putAll(passwords);
        mysql = new GenericContainer<>("mysql:8.4")
                .withEnv(env)
                .withExposedPorts(3306)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(REPO.resolve("scripts/mysql/init-accounts.sh"), 0100644),
                        "/docker-entrypoint-initdb.d/01-init-accounts.sh")
                .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M", "--max-connections=80")
                .withReuse(false)
                .waitingFor(Wait.forLogMessage(".*mysqld: ready for connections.*port: 3306.*\\n", 1)
                        .withStartupTimeout(java.time.Duration.ofMinutes(4)))
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withMemory(512L * 1024 * 1024).withMemorySwap(512L * 1024 * 1024)
                        .withPublishAllPorts(false)
                        .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), new ExposedPort(3306))));
        mysql.start();
        // ownership check: the server we talk to is the container we started
        try (Connection c = root(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT @@hostname, @@version")) {
            rs.next();
            assertThat(mysql.getContainerId()).startsWith(rs.getString(1));
            assertThat(rs.getString(2)).startsWith("8.4");
        }
        // decoys that a mis-escaped `_` wildcard or a prefix grant would expose
        try (Connection c = root(); Statement st = c.createStatement()) {
            for (String s : SERVICES) {
                st.execute("CREATE DATABASE `marketplaceX" + s + "`");        // matches an UNESCAPED marketplace_<svc>
                st.execute("CREATE DATABASE `marketplace_" + s + "_decoy`");   // prefix of the real name
                st.execute("CREATE TABLE `marketplaceX" + s + "`.secret (id INT PRIMARY KEY)");
                st.execute("CREATE TABLE `marketplace_" + s + "_decoy`.secret (id INT PRIMARY KEY)");
            }
        }
        // the real production migrations, applied by the real migration accounts
        for (String s : SERVICES) {
            Flyway fw = Flyway.configure()
                    .dataSource(url("marketplace_" + s), "mp_" + s + "_migrate", pw(s, "MIGRATION"))
                    .locations("filesystem:" + REPO.resolve(s + "-service/src/main/resources/db/migration"))
                    .cleanDisabled(true).load();
            assertThat(fw.migrate().success).as("migration of " + s).isTrue();
        }
    }

    @AfterAll
    void stop() {
        if (mysql != null) {
            mysql.stop();
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private String url(String db) {
        return "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/" + db
                + "?sslMode=PREFERRED&allowPublicKeyRetrieval=true";
    }

    private Connection root() throws SQLException {
        return DriverManager.getConnection(url(""), "root", rootPassword);
    }

    private String pw(String svc, String kind) {
        return passwords.get("MYSQL_" + upper(svc) + "_" + kind + "_PASSWORD");
    }

    private Connection app(String svc) throws SQLException {
        return DriverManager.getConnection(url("marketplace_" + svc), "mp_" + svc + "_app", pw(svc, "APP"));
    }

    private Connection migrate(String svc) throws SQLException {
        return DriverManager.getConnection(url("marketplace_" + svc), "mp_" + svc + "_migrate", pw(svc, "MIGRATION"));
    }

    private static void assertDenied(Connection c, String sql) {
        assertThatThrownBy(() -> {
            try (Statement st = c.createStatement()) {
                st.execute(sql);
            }
        }).as(sql).isInstanceOfSatisfying(SQLException.class,
                e -> assertThat(DENIED).as("error code %d for %s", e.getErrorCode(), sql).contains(e.getErrorCode()));
    }

    private String scalar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static final Pattern GRANT = Pattern.compile("^GRANT (.+) ON `(.+)`\\.\\* TO `(.+)`@`%`$");

    // ---- tests -----------------------------------------------------------------------------------------

    @Test
    void initializationCreatedExactlyTheNineSchemasAndEighteenAccounts() throws Exception {
        try (Connection c = root()) {
            Set<String> schemas = new TreeSet<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SHOW DATABASES LIKE 'marketplace%'")) {
                while (rs.next()) {
                    schemas.add(rs.getString(1));
                }
            }
            for (String s : SERVICES) {
                assertThat(schemas).contains("marketplace_" + s);
            }
            Set<String> users = new TreeSet<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT user, host FROM mysql.user WHERE user LIKE 'mp\\_%'")) {
                while (rs.next()) {
                    assertThat(rs.getString(2)).isEqualTo("%");
                    users.add(rs.getString(1));
                }
            }
            Set<String> expected = new TreeSet<>();
            SERVICES.forEach(s -> {
                expected.add("mp_" + s + "_app");
                expected.add("mp_" + s + "_migrate");
            });
            assertThat(users).isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @MethodSource("services")
    void grantsAreExactlyTheDesignedOnesAndEscapeTheUnderscore(String svc) throws Exception {
        try (Connection c = root(); Statement st = c.createStatement()) {
            for (String kind : List.of("app", "migrate")) {
                List<String> grants = new ArrayList<>();
                try (ResultSet rs = st.executeQuery("SHOW GRANTS FOR 'mp_" + svc + "_" + kind + "'@'%'")) {
                    while (rs.next()) {
                        grants.add(rs.getString(1));
                    }
                }
                assertThat(grants).as("grants of mp_%s_%s", svc, kind).hasSize(2);
                assertThat(grants).noneMatch(g -> g.contains("GRANT OPTION"));
                assertThat(grants.get(0)).isEqualTo("GRANT USAGE ON *.* TO `mp_" + svc + "_" + kind + "`@`%`");
                Matcher m = GRANT.matcher(grants.get(1));
                assertThat(m.matches()).as(grants.get(1)).isTrue();
                assertThat(m.group(2)).as("schema pattern must escape the underscore").isEqualTo("marketplace\\_" + svc);
                Set<String> privs = new TreeSet<>(List.of(m.group(1).split(",\\s*")));
                assertThat(privs).isEqualTo(new TreeSet<>(kind.equals("app") ? RUNTIME : MIGRATE));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("services")
    void migrationAccountAppliedAllMigrationsAndRuntimeAccountSeesThem(String svc) throws Exception {
        long files;
        try (Stream<Path> f = Files.list(REPO.resolve(svc + "-service/src/main/resources/db/migration"))) {
            files = f.filter(p -> p.getFileName().toString().endsWith(".sql")).count();
        }
        try (Connection c = app(svc)) {
            assertThat(scalar(c, "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1")).isEqualTo(String.valueOf(files));
            assertThat(scalar(c, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name <> 'flyway_schema_history'"))
                    .as("application tables visible to the runtime account").isNotEqualTo("0");
        }
    }

    @ParameterizedTest
    @MethodSource("services")
    void runtimeAccountDoesCrudButNoDdl_andMigrationAccountDoesDdl(String svc) throws Exception {
        try (Connection m = migrate(svc); Statement ms = m.createStatement()) {
            ms.execute("CREATE TABLE t10_probe (id INT PRIMARY KEY, v VARCHAR(20))");
            ms.execute("CREATE INDEX t10_idx ON t10_probe (v)");
            ms.execute("ALTER TABLE t10_probe ADD COLUMN extra INT NULL");
            try (Connection a = app(svc); Statement as = a.createStatement()) {
                assertThat(as.executeUpdate("INSERT INTO t10_probe (id, v) VALUES (1, 'synthetic')")).isEqualTo(1);
                assertThat(scalar(a, "SELECT v FROM t10_probe WHERE id = 1")).isEqualTo("synthetic");
                assertThat(as.executeUpdate("UPDATE t10_probe SET v = 'changed' WHERE id = 1")).isEqualTo(1);
                try (ResultSet rs = as.executeQuery("SELECT v FROM t10_probe WHERE id = 1 FOR UPDATE")) { // pessimistic locking path
                    assertThat(rs.next()).isTrue();
                }
                assertThat(as.executeUpdate("DELETE FROM t10_probe WHERE id = 1")).isEqualTo(1);
                // runtime DDL is denied
                assertDenied(a, "CREATE TABLE t10_other (id INT)");
                assertDenied(a, "ALTER TABLE t10_probe ADD COLUMN x INT");
                assertDenied(a, "CREATE INDEX t10_idx2 ON t10_probe (extra)");
                assertDenied(a, "DROP TABLE t10_probe");
                assertDenied(a, "TRUNCATE TABLE t10_probe");
                assertDenied(a, "CREATE TRIGGER t10_trg BEFORE INSERT ON t10_probe FOR EACH ROW SET NEW.v = 'x'");
                assertDenied(a, "CREATE VIEW t10_view AS SELECT 1");
                assertDenied(a, "CREATE PROCEDURE t10_p() SELECT 1");
                assertDenied(a, "LOCK TABLES t10_probe WRITE");
            }
            // migration account is not a runtime superuser either, and cannot destroy tables or its own schema
            assertDenied(m, "DROP TABLE t10_probe");
            assertDenied(m, "TRUNCATE TABLE t10_probe");
            assertDenied(m, "DROP DATABASE marketplace_" + svc);
            assertDenied(m, "RENAME TABLE t10_probe TO t10_renamed");
            assertDenied(m, "CREATE TRIGGER t10_trg2 BEFORE INSERT ON t10_probe FOR EACH ROW SET NEW.v = 'x'");
            assertDenied(m, "CREATE VIEW t10_view2 AS SELECT 1");
        }
        try (Connection r = root(); Statement rs = r.createStatement()) { // cleanup as the administrator
            rs.execute("DROP TABLE `marketplace_" + svc + "`.t10_probe");
        }
    }

    @ParameterizedTest
    @MethodSource("services")
    void noAccountCanTouchAnotherServicesSchemaOrAnyDecoy(String svc) throws Exception {
        List<String> foreign = new ArrayList<>();
        for (String o : SERVICES) {
            if (!o.equals(svc)) {
                foreign.add("marketplace_" + o);
            }
        }
        for (String s : SERVICES) {
            foreign.add("marketplaceX" + s);          // would match an unescaped grant
            foreign.add("marketplace_" + s + "_decoy"); // prefix of a real name
        }
        // `marketplaceX<svc>` and `marketplace_<svc>_decoy` of the SAME service are foreign as well
        for (Connection c : new Connection[] { app(svc), migrate(svc) }) {
            try (c) {
                for (String db : foreign) {
                    String table = db.startsWith("marketplace_") && !db.endsWith("_decoy") ? "flyway_schema_history" : "secret";
                    assertDenied(c, "SELECT 1 FROM `" + db + "`." + table + " LIMIT 1");
                    assertDenied(c, "INSERT INTO `" + db + "`." + table + " VALUES (999999)");
                    assertDenied(c, "DELETE FROM `" + db + "`." + table);
                    assertDenied(c, "CREATE TABLE `" + db + "`.t10_x (id INT)");
                    assertDenied(c, "USE `" + db + "`");
                }
                // administrative operations
                assertDenied(c, "CREATE DATABASE t10_new_schema");
                assertDenied(c, "DROP DATABASE marketplace_" + svc);
                assertDenied(c, "CREATE USER 't10_u'@'%' IDENTIFIED BY 'x'");
                assertDenied(c, "GRANT SELECT ON *.* TO 'mp_" + svc + "_app'@'%'");
                assertDenied(c, "SELECT user FROM mysql.user");
                assertDenied(c, "SET GLOBAL max_connections = 5");
                // visibility: only the own schema (plus system schemas) can be listed
                Set<String> visible = new TreeSet<>();
                try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SHOW DATABASES")) {
                    while (rs.next()) {
                        visible.add(rs.getString(1));
                    }
                }
                visible.removeAll(Set.of("information_schema", "performance_schema"));
                assertThat(visible).containsExactly("marketplace_" + svc);
            }
        }
    }

    @Test
    void controlAnUnescapedGrantWouldHaveExposedTheDecoy_soTheDecoyChecksAreMeaningful() throws Exception {
        try (Connection c = root(); Statement st = c.createStatement()) {
            String pw = random();
            st.execute("CREATE USER 't10_unescaped'@'%' IDENTIFIED BY '" + pw + "'");
            st.execute("GRANT SELECT ON `marketplace_auth`.* TO 't10_unescaped'@'%'"); // the mistake: no backslash
            try (Connection u = DriverManager.getConnection(url(""), "t10_unescaped", pw)) {
                assertThat(scalar(u, "SELECT COUNT(*) FROM `marketplaceXauth`.secret")).isEqualTo("0"); // readable: wildcard leaked
            } finally {
                st.execute("DROP USER 't10_unescaped'@'%'");
            }
        }
    }

    @ParameterizedTest
    @MethodSource("services")
    void wrongOrMissingCredentialsNeverFallBackToAnotherIdentity(String svc) {
        String db = "marketplace_" + svc;
        assertThatThrownBy(() -> DriverManager.getConnection(url(db), "mp_" + svc + "_app", pw(svc, "APP") + "x"))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getErrorCode()).isEqualTo(1045));
        assertThatThrownBy(() -> DriverManager.getConnection(url(db), "mp_" + svc + "_app", ""))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getErrorCode()).isEqualTo(1045));
        // runtime password does not open the migration account and vice versa
        assertThatThrownBy(() -> DriverManager.getConnection(url(db), "mp_" + svc + "_migrate", pw(svc, "APP")))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getErrorCode()).isEqualTo(1045));
        // an application password never works for root, nor for an anonymous user
        assertThatThrownBy(() -> DriverManager.getConnection(url(db), "root", pw(svc, "APP")))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getErrorCode()).isEqualTo(1045));
        assertThatThrownBy(() -> DriverManager.getConnection(url(db), "", pw(svc, "APP")))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(DENIED).contains(e.getErrorCode()));
        // another service's account with this service's password
        String other = SERVICES.get((SERVICES.indexOf(svc) + 1) % SERVICES.size());
        assertThatThrownBy(() -> DriverManager.getConnection(url(db), "mp_" + other + "_app", pw(svc, "APP")))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getErrorCode()).isEqualTo(1045));
    }

    @Test
    void rerunningTheInitializationKeepsExistingPasswordsAndGrants() throws Exception {
        // an operator re-runs the script with DIFFERENT passwords: accounts that exist must keep theirs
        StringBuilder envFile = new StringBuilder();
        passwords.keySet().forEach(k -> envFile.append(k).append('=').append(random()).append('\n'));
        mysql.copyFileToContainer(Transferable.of(envFile.toString().getBytes(StandardCharsets.UTF_8), 0600), "/tmp/other.env");
        var r = mysql.execInContainer("bash", "-c", "set -a; . /tmp/other.env; set +a; bash /docker-entrypoint-initdb.d/01-init-accounts.sh");
        mysql.execInContainer("rm", "-f", "/tmp/other.env");
        assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        assertThat(r.getStdout() + r.getStderr()).doesNotContain(rootPassword);
        for (String s : SERVICES) {
            try (Connection c = app(s)) { // original password still valid
                assertThat(scalar(c, "SELECT 1")).isEqualTo("1");
            }
        }
        grantsAreExactlyTheDesignedOnesAndEscapeTheUnderscore("auth");
    }

    @Test
    void invalidPasswordsAbortBeforeAnyChange_andAreNeverEchoed() throws Exception {
        String bad = "quote'inside-" + random();
        String short_ = "short";
        for (String candidate : List.of(bad, short_, "")) {
            StringBuilder envFile = new StringBuilder();
            passwords.forEach((k, v) -> envFile.append(k).append('=').append(v).append('\n'));
            envFile.append("MYSQL_REVIEW_APP_PASSWORD='").append(candidate.replace("'", "'\\''")).append("'\n");
            mysql.copyFileToContainer(Transferable.of(envFile.toString().getBytes(StandardCharsets.UTF_8), 0600), "/tmp/bad.env");
            var r = mysql.execInContainer("bash", "-c", "set -a; . /tmp/bad.env; set +a; bash /docker-entrypoint-initdb.d/01-init-accounts.sh");
            mysql.execInContainer("rm", "-f", "/tmp/bad.env");
            assertThat(r.getExitCode()).isNotZero();
            assertThat(r.getStderr()).contains("MYSQL_REVIEW_APP_PASSWORD");
            if (!candidate.isEmpty()) {
                assertThat(r.getStdout() + r.getStderr()).doesNotContain(candidate);
            }
        }
    }

    @Test
    void kubernetesInitConfigMapCarriesTheSameScript() throws Exception {
        String script = Files.readString(REPO.resolve("scripts/mysql/init-accounts.sh"), StandardCharsets.UTF_8);
        StringBuilder indented = new StringBuilder();
        for (String line : script.stripTrailing().split("\n", -1)) {
            indented.append(line.isEmpty() ? "" : "    " + line).append('\n');
        }
        String cm = Files.readString(REPO.resolve("k8s/infra/mysql-init-configmap.yaml"), StandardCharsets.UTF_8);
        assertThat(cm).contains(indented.toString());
    }

    @Test
    void noAccountOrGrantIsGlobalOrCarriesGrantOption() throws Exception {
        try (Connection c = root(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT user FROM mysql.user WHERE user LIKE 'mp\\_%' AND (Grant_priv = 'Y' OR Super_priv = 'Y' OR Create_user_priv = 'Y' OR Select_priv = 'Y' OR Create_priv = 'Y')")) {
            assertThat(rs.next()).as("no mp_ account holds a global privilege").isFalse();
        }
        try (Connection c = root(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM mysql.db WHERE user LIKE 'mp\\_%' AND Grant_priv = 'Y'")) {
            rs.next();
            assertThat(rs.getInt(1)).isZero();
        }
        Set<String> seen = new HashSet<>();
        try (Connection c = root(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT db) FROM mysql.db WHERE user LIKE 'mp\\_%'")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(9);
        }
        assertThat(seen).isEmpty();
    }
}
