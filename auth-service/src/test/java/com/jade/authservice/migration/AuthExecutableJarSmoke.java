package com.jade.authservice.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Smoke test of the PACKAGED auth-service executable JAR (java -jar in a separate JVM) against an
 * owned, throw-away MySQL 8.4 container. Deliberately NOT named *Test/*IT: it is not part of the
 * 32-test baseline and runs only when selected (-Dtest=AuthExecutableJarSmoke) after
 * `mvn package -DskipTests` has produced the jar. No token, password, hash or raw response is
 * printed; only booleans, counts and timings.
 */
class AuthExecutableJarSmoke {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final Pattern BCRYPT = Pattern.compile("^\\$2[aby]\\$\\d\\d\\$.{53}$");
    private static final Pattern STARTED = Pattern.compile("Started AuthServiceApplication in ([0-9.]+) seconds");
    private static final Path OUT = Paths.get("target", "smoke");

    private Process app;
    private int port;

    private static void report(String k, Object v) {
        System.out.println("SMOKE " + k + " = " + v);
    }

    // ---------- jar identity ----------

    private static Path locateJar() throws Exception {
        File[] jars = new File("target").listFiles((d, n) -> n.endsWith("-exec.jar")); // Dockerfile glob
        assertNotNull(jars);
        assertEquals(1, jars.length, "exactly one *-exec.jar must match the Dockerfile glob");
        Path jar = jars[0].toPath().toAbsolutePath();
        try (JarFile jf = new JarFile(jar.toFile())) {
            var mf = jf.getManifest().getMainAttributes();
            report("jar.name", jar.getFileName());
            report("jar.bytes", Files.size(jar));
            report("jar.main-class", mf.getValue("Main-Class"));
            report("jar.start-class", mf.getValue("Start-Class"));
            // the production application.yml inside the jar (placeholders only) must validate the schema
            try (var in = jf.getInputStream(jf.getEntry("BOOT-INF/classes/application.yml"))) {
                String yml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(yml.contains("ddl-auto: validate"), "packaged config must use ddl-auto validate");
                assertFalse(yml.contains("create"), "packaged config must not generate schema");
            }
            assertTrue(jf.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/lib/flyway-core-")));
            assertTrue(jf.stream().noneMatch(e -> e.getName().contains("application-test")));
        }
        report("jar.sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar))));
        return jar;
    }

    // ---------- process control ----------

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private Process launch(Path jar, Map<String, String> env, Path log) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        assertEquals("21", System.getProperty("java.specification.version"), "smoke must run on Java 21");
        ProcessBuilder pb = new ProcessBuilder(java, "-Xmx256m", "-jar", jar.toString());
        pb.environment().clear();                       // no inherited secrets or development configuration
        pb.environment().putAll(env);
        pb.directory(OUT.toFile());                     // empty working dir: no stray application.yml / .env
        pb.redirectErrorStream(true).redirectOutput(log.toFile());
        return pb.start();
    }

    private long startAndWait(Path jar, Map<String, String> env, Path log) throws Exception {
        long t0 = System.nanoTime();
        app = launch(jar, env, log);
        long deadline = System.nanoTime() + Duration.ofSeconds(150).toNanos();
        while (System.nanoTime() < deadline) {
            assertTrue(app.isAlive(), "application process exited during startup (see sanitized log summary)");
            try {
                var r = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                        .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200 && "UP".equals(JSON.readTree(r.body()).path("status").asText())) {
                    return (System.nanoTime() - t0) / 1_000_000;
                }
            } catch (IOException ignored) {
                // not up yet
            }
            Thread.sleep(500);
        }
        throw new AssertionError("application did not become healthy within 150 s");
    }

    private int stopGracefully() throws Exception {
        app.destroy();                                  // SIGTERM
        if (!app.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            app.destroyForcibly();
            app.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            throw new AssertionError("application did not stop gracefully within 30 s");
        }
        return app.exitValue();
    }

    // ---------- HTTP helpers ----------

    private HttpResponse<String> post(String path, String body, String bearer) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode gql(String query, String bearer, int[] statusOut) throws Exception {
        var r = post("/graphql", JSON.writeValueAsString(Map.of("query", query)), bearer);
        statusOut[0] = r.statusCode();
        return JSON.readTree(r.body());
    }

    private static String q(String s) {
        return JSON.valueToTree(s).toString();
    }

    private static String authMutation(String op, String email, String password, String role) {
        String roleField = role == null ? "" : ", role: " + role;
        String extra = op.equals("register") ? ", firstName: \"Smoke\", lastName: \"Test\"" + roleField : "";
        return "mutation { " + op + "(request: {email: " + q(email) + ", password: " + q(password) + extra
                + "}) { token userId email roles } }";
    }

    // ---------- DB helpers (owned database only) ----------

    private static String scalar(String url, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(url, OwnedMySqlContainer.USER, OwnedMySqlContainer.password());
                Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static List<String> rows(String url, String sql, int cols) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url, OwnedMySqlContainer.USER, OwnedMySqlContainer.password());
                Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= cols; i++) {
                    sb.append(rs.getString(i)).append('|');
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    private static String scanLog(Path log, String... secrets) throws IOException {
        String text = Files.readString(log);
        for (String s : secrets) {
            assertFalse(text.contains(s), "log must not contain a secret value");
        }
        long warn = text.lines().filter(l -> l.contains(" WARN ")).count();
        long error = text.lines().filter(l -> l.contains(" ERROR ")).count();
        return warn + " warn, " + error + " error lines";
    }

    // ---------- the smoke test ----------

    @Test
    void packagedJar_startsMigratesServesAndRestarts() throws Exception {
        Files.createDirectories(OUT);
        Path jar = locateJar();

        // owned database + ownership verification BEFORE the application is launched
        String db = OwnedMySqlContainer.newDatabase();
        String url = OwnedMySqlContainer.urlFor(db);
        OwnedMySqlContainer.verifyBeforeMigration(url, OwnedMySqlContainer.USER, db);
        assertEquals("0", scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"),
                "smoke database must be empty before first startup");
        var c = OwnedMySqlContainer.get();
        report("mysql.published-on-loopback-only", c.getContainerInfo().getHostConfig().getPortBindings()
                .getBindings().values().stream().flatMap(java.util.Arrays::stream)
                .allMatch(b -> "127.0.0.1".equals(b.getHostIp())));

        byte[] rnd = new byte[36];
        new SecureRandom().nextBytes(rnd);
        String jwtSecret = Base64.getEncoder().encodeToString(rnd);          // 48 chars >= 32 bytes
        String dbPassword = OwnedMySqlContainer.password();
        port = freePort();
        Map<String, String> env = new java.util.HashMap<>(Map.of(
                "PATH", "/usr/bin:/bin",
                "LANG", "en_US.UTF-8",
                "MYSQL_HOST", "127.0.0.1",
                "MYSQL_PORT", String.valueOf(c.getMappedPort(3306)),
                "MYSQL_DATABASE", db,
                "MYSQL_USER", OwnedMySqlContainer.USER,
                "MYSQL_PASSWORD", dbPassword,
                "JWT_SECRET", jwtSecret,
                "SERVER_PORT", String.valueOf(port),
                "SERVER_ADDRESS", "127.0.0.1"));
        String orderKey = syntheticKey();
        String sellerKey = syntheticKey();
        env.put("INTERNAL_AUTH_KEY_ORDER_SERVICE", orderKey);
        env.put("INTERNAL_AUTH_KEY_SELLER_SERVICE", sellerKey);

        String buyer = "smoke-" + UUID.randomUUID() + "@example.test";
        String buyerPw = "Syn-" + UUID.randomUUID();
        Path log1 = OUT.resolve("first-start.log");
        Path log2 = OUT.resolve("second-start.log");
        try {
            // ----- first startup -----
            long ms1 = startAndWait(jar, env, log1);
            report("start1.health-ready-ms", ms1);
            report("start1.process-alive", app.isAlive());
            String logText = Files.readString(log1);
            var m = STARTED.matcher(logText);
            report("start1.spring-reported-seconds", m.find() ? m.group(1) : "n/a");
            report("start1.log-successfully-applied-3", logText.contains("Successfully applied 3 migrations"));
            report("start1.active-profile-none", logText.contains("No active profile set"));
            assertTrue(app.isAlive());
            report("start1.rss-kb", rss(app.pid()));
            report("start1.listeners", listeners(app.pid()));

            List<String> history1 = rows(url, "SELECT installed_rank, version, description, checksum, success "
                    + "FROM flyway_schema_history ORDER BY installed_rank", 5);
            report("flyway.history-rows", history1.size());
            assertEquals(3, history1.size());
            assertTrue(history1.stream().allMatch(r -> r.endsWith("|1|")), "all migrations successful");
            assertEquals("1,2,3", String.join(",", rows(url, "SELECT version FROM flyway_schema_history ORDER BY installed_rank", 1)
                    .stream().map(s -> s.replace("|", "")).toList()));
            report("db.tables", rows(url, "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY 1", 1));
            String adminHash = scalar(url, "SELECT password FROM users WHERE email = 'admin@marketplace.local'");
            report("admin.seeded-account-exists", adminHash != null);
            report("admin.credential-neutralised (not BCrypt format)", adminHash != null && !BCRYPT.matcher(adminHash).matches());
            assertFalse(BCRYPT.matcher(adminHash).matches());

            // ----- functional checks through the real API -----
            int[] st = new int[1];
            // Role handling through the packaged service: omitted role -> BUYER; ADMIN and unknown roles rejected
            String omitted = "norole-" + UUID.randomUUID() + "@example.test";
            JsonNode noRole = gql(authMutation("register", omitted, buyerPw, null), null, st);
            report("api.register-omitted-role.http", st[0]);
            report("api.register-omitted-role.business-success", noRole.path("errors").isMissingNode());
            assertTrue(noRole.path("errors").isMissingNode());
            assertEquals("BUYER", noRole.path("data").path("register").path("roles").get(0).asText());
            JsonNode badRole = gql(authMutation("register", "badrole-" + UUID.randomUUID() + "@example.test", buyerPw, "SUPERUSER"), null, st);
            report("api.register-unknown-role.has-errors", badRole.has("errors"));
            assertTrue(badRole.has("errors"));
            JsonNode reg = gql(authMutation("register", buyer, buyerPw, null), null, st);
            report("api.register.http", st[0]);
            report("api.register.errors", reg.path("errors").findValuesAsText("message"));
            report("api.register.data-null", reg.path("data").isNull() || reg.path("data").path("register").isNull());
            assertEquals(200, st[0]);
            assertTrue(reg.path("errors").isMissingNode() && !reg.path("data").path("register").path("token").asText().isEmpty());
            assertEquals(buyer, reg.path("data").path("register").path("email").asText());
            assertEquals("BUYER", reg.path("data").path("register").path("roles").get(0).asText());
            report("api.register.business-success", true);
            long userId = reg.path("data").path("register").path("userId").asLong();

            JsonNode login = gql(authMutation("login", buyer, buyerPw, null), null, st);
            report("api.login.http", st[0]);
            String token = login.path("data").path("login").path("token").asText();
            assertTrue(login.path("errors").isMissingNode() && !token.isEmpty());
            report("api.login.business-success", true);

            JsonNode bad = gql(authMutation("login", buyer, "Wrong-" + UUID.randomUUID(), null), null, st);
            report("api.login-wrong-password.http", st[0]);
            report("api.login-wrong-password.has-errors", bad.has("errors"));
            report("api.login-wrong-password.error-types", bad.path("errors").findValuesAsText("classification"));
            assertTrue(bad.has("errors") && absent(bad.path("data").path("login")));

            String adminEmail = "smoke-admin-" + UUID.randomUUID() + "@example.test";
            JsonNode adm = gql(authMutation("register", adminEmail, buyerPw, "ADMIN"), null, st);
            report("api.register-admin.http", st[0]);
            report("api.register-admin.has-errors", adm.has("errors"));
            report("api.register-admin.error-types", adm.path("errors").findValuesAsText("classification"));
            assertTrue(adm.has("errors") && absent(adm.path("data").path("register")));
            assertEquals("0", scalar(url, "SELECT COUNT(*) FROM users WHERE email = " + sqlStr(adminEmail)));

            JsonNode me = gql("query { me { email roles } }", token, st);
            report("api.me-authenticated.http", st[0]);
            assertEquals(buyer, me.path("data").path("me").path("email").asText());
            report("api.me-authenticated.business-success", true);
            JsonNode meAnon = gql("query { me { email } }", null, st);
            report("api.me-anonymous.http", st[0]);
            report("api.me-anonymous.has-errors", meAnon.has("errors"));
            assertTrue(meAnon.has("errors") && absent(meAnon.path("data").path("me")));

            var internalAnon = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/users/" + userId)).build(),
                    HttpResponse.BodyHandlers.ofString());
            var internalAuth = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/users/" + userId))
                    .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString());
            report("api.internal-user.anonymous.http", internalAnon.statusCode());
            report("api.internal-user.end-user-token-only.http", internalAuth.statusCode());
            assertEquals(401, internalAnon.statusCode());
            // an ordinary user token must NOT reach a service-only endpoint
            assertEquals(403, internalAuth.statusCode());

            // legitimate callers, signed with the (synthetic) keys this run gave the jar
            String orderToken = serviceToken("order-service", orderKey, "auth-service");
            String sellerToken = serviceToken("seller-service", sellerKey, "auth-service");
            String internalUrl = "http://127.0.0.1:" + port + "/internal/users/" + userId;
            int orderCall = internalGet(internalUrl, token, orderToken);
            int sellerCall = internalGet(internalUrl, token, sellerToken);
            int wrongAudience = internalGet(internalUrl, token, serviceToken("order-service", orderKey, "payment-service"));
            int wrongKey = internalGet(internalUrl, token, serviceToken("order-service", sellerKey, "auth-service"));
            report("api.internal-user.order-service-token.http", orderCall);
            report("api.internal-user.seller-service-token(not entitled).http", sellerCall);
            report("api.internal-user.wrong-audience.http", wrongAudience);
            report("api.internal-user.wrong-key.http", wrongKey);
            assertEquals(200, orderCall);
            assertEquals(403, sellerCall);
            assertEquals(401, wrongAudience);
            assertEquals(401, wrongKey);

            // privilege escalation through the internal seller-role endpoint is closed to plain users
            var escalate = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/users/me/roles/seller"))
                    .header("Authorization", "Bearer " + token).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            report("api.internal-self-grant-seller.end-user-token-only.http", escalate.statusCode());
            assertEquals(403, escalate.statusCode());
            var viaSeller = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/users/me/roles/seller"))
                    .header("Authorization", "Bearer " + token).header("X-Service-Authorization", "Bearer " + sellerToken)
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            report("api.internal-grant-seller.via-seller-service.http", viaSeller.statusCode());
            assertEquals(204, viaSeller.statusCode());

            // ----- persistence evidence from the owned DB -----
            String stored = scalar(url, "SELECT password FROM users WHERE email = " + sqlStr(buyer));
            report("db.buyer-persisted", stored != null);
            report("db.buyer-password-is-bcrypt", stored != null && BCRYPT.matcher(stored).matches());
            assertTrue(BCRYPT.matcher(stored).matches());
            // SELLER was granted through the legitimate seller-service path above; the rejected self-grant added nothing
            assertEquals("BUYER,SELLER", scalar(url, "SELECT GROUP_CONCAT(role ORDER BY role) FROM user_roles ur JOIN users u ON u.id = ur.user_id WHERE u.email = " + sqlStr(buyer)));
            assertEquals("3", scalar(url, "SELECT COUNT(*) FROM users"));
            String createdBefore = scalar(url, "SELECT CONCAT(id, '/', created_at) FROM users WHERE email = " + sqlStr(buyer));
            report("start1.log-scan", scanLog(log1, jwtSecret, dbPassword, buyerPw, token));

            // ----- graceful stop, same database, same jar -----
            int exit1 = stopGracefully();
            report("stop1.exit-code", exit1);
            assertFalse(app.isAlive());

            long ms2 = startAndWait(jar, env, log2);
            report("start2.health-ready-ms", ms2);
            String logText2 = Files.readString(log2);
            var m2 = STARTED.matcher(logText2);
            report("start2.spring-reported-seconds", m2.find() ? m2.group(1) : "n/a");
            report("start2.log-schema-up-to-date", logText2.contains("No migration necessary"));
            report("start2.log-applied-migrations-line", logText2.contains("Successfully applied"));
            report("start2.rss-kb", rss(app.pid()));
            assertEquals(history1, rows(url, "SELECT installed_rank, version, description, checksum, success "
                    + "FROM flyway_schema_history ORDER BY installed_rank", 5), "migration history unchanged after restart");
            report("restart.flyway-history-identical", true);
            assertEquals("3", scalar(url, "SELECT COUNT(*) FROM users"));
            assertEquals(createdBefore, scalar(url, "SELECT CONCAT(id, '/', created_at) FROM users WHERE email = " + sqlStr(buyer)));
            report("restart.buyer-row-unchanged", true);
            JsonNode login2 = gql(authMutation("login", buyer, buyerPw, null), null, st);
            assertTrue(login2.path("errors").isMissingNode() && !login2.path("data").path("login").path("token").asText().isEmpty());
            report("restart.login-succeeds", true);
            // the token issued by the FIRST process is still valid (same JWT secret, DB-backed user)
            JsonNode me2 = gql("query { me { email } }", token, st);
            assertEquals(buyer, me2.path("data").path("me").path("email").asText());
            report("restart.old-token-still-valid", true);
            report("start2.log-scan", scanLog(log2, jwtSecret, dbPassword, buyerPw, token));
            int exit2 = stopGracefully();
            report("stop2.exit-code", exit2);
        } finally {
            if (app != null && app.isAlive()) {
                app.destroyForcibly();
            }
        }
    }

    private static boolean absent(JsonNode n) {
        return n.isMissingNode() || n.isNull();
    }

    private static String sqlStr(String s) {
        assertTrue(s.matches("[A-Za-z0-9@._-]+"));
        return "'" + s + "'";
    }

    private static String rss(long pid) throws Exception {
        Process p = new ProcessBuilder("/bin/ps", "-o", "rss=", "-p", String.valueOf(pid)).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        p.waitFor();
        return out;
    }

    /** Listening TCP sockets of the process, for the report only: lsof where macOS has it, ss on Linux. */
    private static String listeners(long pid) throws Exception {
        boolean lsof = java.nio.file.Files.isExecutable(java.nio.file.Path.of("/usr/sbin/lsof"));
        Process p = (lsof
                ? new ProcessBuilder("/usr/sbin/lsof", "-nP", "-a", "-iTCP", "-sTCP:LISTEN", "-p", String.valueOf(pid))
                : new ProcessBuilder("ss", "-H", "-ltnp")).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        return (lsof
                ? out.lines().skip(1).map(l -> l.substring(l.indexOf("TCP")))
                : out.lines().filter(l -> l.contains("pid=" + pid + ",")).map(l -> "TCP " + l.split("\\s+")[3] + " (LISTEN)"))
                .toList().toString();
    }

    /** Fresh random synthetic service-to-service key for this run; never printed. */
    private static String syntheticKey() {
        byte[] k = new byte[36];
        new java.security.SecureRandom().nextBytes(k);
        return java.util.Base64.getEncoder().encodeToString(k);
    }

    private static String serviceToken(String caller, String key, String audience) {
        var p = new com.jade.internalauth.InternalAuthProperties();
        p.setServiceName(caller);
        p.setSigningKey(key);
        return new com.jade.internalauth.InternalServiceTokens(p, "unrelated-synthetic-user-jwt-secret-0123456789")
                .issue(audience);
    }

    private static int internalGet(String url, String userToken, String serviceToken) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + userToken)
                .header("X-Service-Authorization", "Bearer " + serviceToken).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
