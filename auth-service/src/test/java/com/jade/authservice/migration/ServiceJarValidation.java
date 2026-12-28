package com.jade.authservice.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Generic validation of the PACKAGED executable JAR of one other service (selected by parameter),
 * against owned throw-away infrastructure. Not named *Test/*IT: not part of the 32-test baseline;
 * run explicitly with -Dtest=ServiceJarValidation after `mvn package -DskipTests`.
 *
 * Phase S (schema): the migrations extracted from the packaged JAR are applied by the Flyway API to
 * a fresh, service-tagged database; history/tables are checked and a second migrate must apply nothing.
 * Phase J (jar): the real *-exec.jar is started with java -jar (ddl-auto validate and Flyway exactly
 * as packaged) against another fresh database, then stopped, restarted and re-checked.
 * Nothing sensitive is printed.
 */
class ServiceJarValidation {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final Path OUT = Paths.get("target", "smoke");
    private static final Pattern STARTED = Pattern.compile("Started \\w+ in ([0-9.]+) seconds");

    /** Startup-relevant external dependencies (derived from each service's application.yml and source). */
    private static final Map<String, boolean[]> NEEDS = Map.of( // {redis, kafka}
            "seller-service", new boolean[] { false, false },
            "review-service", new boolean[] { false, true },
            "notification-service", new boolean[] { false, true },
            "payment-service", new boolean[] { false, true },
            "order-service", new boolean[] { false, true },
            "inventory-service", new boolean[] { true, true },
            "cart-service", new boolean[] { true, true },
            "catalog-service", new boolean[] { true, true });

    private Process app;
    private int port;
    private com.sun.net.httpserver.HttpServer sellerStub;

    private static void report(String svc, String k, Object v) {
        System.out.println("VALIDATE " + svc + " " + k + " = " + v);
    }

    @ParameterizedTest
    @ValueSource(strings = { "seller-service", "review-service", "notification-service", "payment-service",
            "order-service", "inventory-service", "cart-service", "catalog-service" })
    void service(String svc) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("validate.services") == null
                || java.util.Arrays.asList(System.getProperty("validate.services").split(",")).contains(svc));
        Files.createDirectories(OUT);
        String tag = svc.replace("-service", "");
        boolean[] needs = NEEDS.get(svc);

        // ---- artifact identity ----
        File[] jars = new File("../" + svc + "/target").listFiles((d, n) -> n.endsWith("-exec.jar"));
        assertTrue(jars != null && jars.length == 1, "exactly one *-exec.jar (Dockerfile glob)");
        Path jar = jars[0].toPath().toAbsolutePath().normalize();
        report(svc, "jar", jar.getFileName() + " (" + Files.size(jar) + " bytes)");
        Path migDir = Files.createTempDirectory("mig-" + tag + "-");
        List<String> migNames = new ArrayList<>();
        try (JarFile jf = new JarFile(jar.toFile())) {
            var es = jf.entries();
            while (es.hasMoreElements()) {
                var e = es.nextElement();
                if (e.getName().matches("BOOT-INF/classes/db/migration/V[^/]+\\.sql")) {
                    String n = e.getName().substring(e.getName().lastIndexOf('/') + 1);
                    migNames.add(n);
                    try (var in = jf.getInputStream(e)) {
                        Files.write(migDir.resolve(n), in.readAllBytes());
                    }
                }
            }
            try (var in = jf.getInputStream(jf.getEntry("BOOT-INF/classes/application.yml"))) {
                String yml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(yml.contains("ddl-auto: validate"));
            }
        }
        migNames.sort(String::compareTo);
        report(svc, "packaged-migrations", migNames);
        assertFalse(migNames.isEmpty());

        // ---- Phase S: isolated schema validation of the packaged migrations ----
        String sdb = OwnedMySqlContainer.newDatabase(tag);
        String surl = OwnedMySqlContainer.urlFor(sdb);
        OwnedMySqlContainer.verifyBeforeMigration(surl, OwnedMySqlContainer.USER, sdb);
        assertTrue(sdb.startsWith(MySqlTestGuard.DB_PREFIX + tag));
        assertEquals("0", scalar(surl, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"));
        Flyway fw = Flyway.configure().dataSource(surl, OwnedMySqlContainer.USER, OwnedMySqlContainer.password())
                .locations("filesystem:" + migDir).cleanDisabled(true).load();
        var r1 = fw.migrate();
        report(svc, "S.flyway-first-migrate.executed", r1.migrationsExecuted + " success=" + r1.success);
        assertTrue(r1.success);
        assertEquals(migNames.size(), r1.migrationsExecuted);
        List<String> hist = rows(surl, "SELECT version, success FROM flyway_schema_history ORDER BY installed_rank", 2);
        report(svc, "S.flyway-history", hist);
        assertTrue(hist.stream().allMatch(h -> h.endsWith("|1|")));
        report(svc, "S.tables", rows(surl, "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY 1", 1));
        var r2 = fw.migrate();
        report(svc, "S.flyway-second-migrate.executed", r2.migrationsExecuted);
        assertEquals(0, r2.migrationsExecuted);
        fw.validate();
        report(svc, "S.result", "PASS isolated schema validation (Flyway only; Hibernate mapping validated in phase J)");

        // ---- Phase J: real executable JAR on another fresh database ----
        AssertionError prodFailure = null;
        try {
            phaseJ(svc, tag, needs, jar, migNames.size(), false);
        } catch (AssertionError | Exception e) {
            report(svc, "J.result", "FAIL real executable JAR startup/verification as packaged: " + abbreviate(e.getMessage()) + " | log: " + rootCause(OUT.resolve(tag + "-start1.log")));
            prodFailure = new AssertionError(svc + " does not start as packaged");
            if (app != null && app.isAlive()) {
                app.destroyForcibly();
            }
            // Degraded diagnostic run (only when the failure is a GraphQL schema/startup failure): GraphQL auto-configuration excluded. NOT production startup.
            boolean graphqlStartupFailure = false;
            try {
                graphqlStartupFailure = Files.readString(OUT.resolve(tag + "-start1.log")).contains("GraphQlSource");
            } catch (IOException ignore) {
                // no log
            }
            if (graphqlStartupFailure) try {
                phaseJ(svc, tag, needs, jar, migNames.size(), true);
            } catch (AssertionError | Exception e2) {
                report(svc, "JD.result", "FAIL even with GraphQL excluded: " + abbreviate(e2.getMessage()) + " | " + rootCause(OUT.resolve(tag + "-degraded-start1.log")));
            }
        }
        if (prodFailure != null) {
            throw prodFailure;
        }
    }

    private static String abbreviate(String m) {
        return m == null ? "null" : (m.length() > 400 ? m.substring(0, 400) : m);
    }

    private static String rootCause(Path log) {
        try {
            List<String> causes = new ArrayList<>();
            for (String l : Files.readAllLines(log)) {
                if (l.startsWith("Caused by:")) {
                    causes.add(l);
                }
            }
            String c = causes.isEmpty() ? "no 'Caused by' line" : causes.get(causes.size() - 1);
            return c.length() > 330 ? c.substring(0, 330) : c;
        } catch (IOException e) {
            return "log unreadable";
        }
    }

    private void phaseJ(String svc, String tag, boolean[] needs, Path jar, int expectedMigrations, boolean degraded) throws Exception {
        String pre = degraded ? "JD." : "J.";
        String logTag = degraded ? tag + "-degraded" : tag;
        String db = OwnedMySqlContainer.newDatabase(tag);
        String url = OwnedMySqlContainer.urlFor(db);
        OwnedMySqlContainer.verifyBeforeMigration(url, OwnedMySqlContainer.USER, db);
        assertTrue(db.startsWith(MySqlTestGuard.DB_PREFIX + tag));
        assertEquals("0", scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"));

        byte[] rnd = new byte[36];
        new SecureRandom().nextBytes(rnd);
        String jwt = Base64.getEncoder().encodeToString(rnd);
        String dbPw = OwnedMySqlContainer.password();
        port = freePort();
        Map<String, String> env = new HashMap<>();
        if (degraded) {
            env.put("SPRING_AUTOCONFIGURE_EXCLUDE", "org.springframework.boot.autoconfigure.graphql.GraphQlAutoConfiguration");
            report(svc, pre + "graphql", "DISABLED (GraphQlAutoConfiguration excluded) - diagnostic only, NOT production startup");
        }
        env.put("PATH", "/usr/bin:/bin");
        env.put("LANG", "en_US.UTF-8");
        env.put("MYSQL_HOST", "127.0.0.1");
        env.put("MYSQL_PORT", String.valueOf(OwnedMySqlContainer.get().getMappedPort(3306)));
        env.put("MYSQL_DATABASE", db);
        env.put("MYSQL_USER", OwnedMySqlContainer.USER);
        env.put("MYSQL_PASSWORD", dbPw);
        env.put("JWT_SECRET", jwt);
        // fresh synthetic service-to-service keys for this run (one per calling service; never reused or printed)
        for (String caller : List.of("order-service", "cart-service", "catalog-service", "seller-service", "review-service")) {
            byte[] k = new byte[36];
            new SecureRandom().nextBytes(k);
            env.put("INTERNAL_AUTH_KEY_" + caller.toUpperCase().replace('-', '_'), Base64.getEncoder().encodeToString(k));
        }
        String ownKey = env.get("INTERNAL_AUTH_KEY_" + svc.toUpperCase().replace('-', '_'));
        if (ownKey != null) { // only services that call other services have a signing key
            env.put("INTERNAL_AUTH_SIGNING_KEY", ownKey);
        }
        env.put("SERVER_PORT", String.valueOf(port));
        env.put("SERVER_ADDRESS", "127.0.0.1");
        // sibling services / external APIs: refused loopback port, never a real endpoint
        for (String s : List.of("CART", "CATALOG", "INVENTORY", "SELLER", "NOTIFICATION", "PAYMENT", "AUTH", "ORDER")) {
            env.put(s + "_SERVICE_URL", "http://127.0.0.1:1");
        }
        env.put("AWS_REGION", "us-east-2");
        env.put("AWS_S3_BUCKET", "synthetic-validation-bucket");
        env.put("AWS_EC2_METADATA_DISABLED", "true");
        if (svc.equals("catalog-service")) {
            // catalog hides products of inactive sellers by asking seller-service: test double (loopback only)
            sellerStub = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            sellerStub.createContext("/internal/sellers/", ex -> {
                byte[] body = "{\"id\":801,\"userId\":1,\"storeName\":\"stub\",\"active\":true}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                try (var os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            sellerStub.start();
            env.put("SELLER_SERVICE_URL", "http://127.0.0.1:" + sellerStub.getAddress().getPort());
            report(svc, pre + "seller-service", "MOCKED by a loopback test double (active seller) - product visibility check");
        }
        String redisDesc = "not configured/needed", kafkaDesc = "not configured/needed";
        if (needs[0]) {
            var redis = OwnedSidecars.redis();
            env.put("REDIS_HOST", "127.0.0.1");
            env.put("REDIS_PORT", String.valueOf(redis.getMappedPort(6379)));
            redisDesc = "REAL owned redis:7 container";
        }
        if (needs[1]) {
            var kafka = OwnedSidecars.kafka();
            env.put("KAFKA_BOOTSTRAP_SERVERS", kafka.getBootstrapServers().replace("PLAINTEXT://", ""));
            kafkaDesc = "REAL owned apache/kafka:3.9.1 container";
        } else {
            env.put("KAFKA_BOOTSTRAP_SERVERS", "127.0.0.1:1");
        }
        report(svc, pre + "redis", redisDesc);
        report(svc, pre + "kafka", kafkaDesc);
        report(svc, pre + "siblings-and-s3", "DISABLED/unreachable (refused loopback port, no AWS credentials)");

        Path log1 = OUT.resolve(logTag + "-start1.log");
        Path log2 = OUT.resolve(logTag + "-start2.log");
        try {
            long ms1 = start(jar, env, log1);
            report(svc, pre + "start1.health-ready-ms", ms1);
            String t1 = Files.readString(log1);
            Matcher m = STARTED.matcher(t1);
            report(svc, pre + "start1.spring-reported-s", m.find() ? m.group(1) : "n/a");
            report(svc, pre + "start1.rss-kb", rss(app.pid()));
            report(svc, pre + "start1.listeners", listeners(app.pid()));
            report(svc, pre + "start1.flyway-log", flywayLines(t1));
            report(svc, pre + "start1.active-profiles", t1.lines().filter(l -> l.contains("profile")).map(l -> l.substring(l.indexOf("The following") >= 0 ? l.indexOf("The following") : l.indexOf("No active"))).findFirst().orElse("n/a"));
            report(svc, pre + "start1.hibernate-sql-log-lines", t1.lines().filter(l -> l.contains("Hibernate:") || l.contains("org.hibernate.SQL")).count());
            report(svc, pre + "start1.kafka-partitions-assigned-lines", t1.lines().filter(l -> l.contains("partitions assigned")).count());
            report(svc, pre + "start1.health", health());
            graphqlChecks(svc, pre + "start1.", url, jwt, true);
            List<String> h1 = rows(url, "SELECT installed_rank, version, checksum, success FROM flyway_schema_history ORDER BY installed_rank", 4);
            assertEquals(expectedMigrations, h1.size());
            report(svc, pre + "start1.flyway-history-rows", h1.size());
            report(svc, pre + "start1.tables", rows(url, "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY 1", 1));
            report(svc, pre + "start1.log-summary", logSummary(log1, jwt, dbPw));
            int x1 = stop();
            report(svc, pre + "stop1.exit-code", x1);

            long ms2 = start(jar, env, log2);
            report(svc, pre + "start2.health-ready-ms", ms2);
            String t2 = Files.readString(log2);
            report(svc, pre + "start2.flyway-log", flywayLines(t2));
            report(svc, pre + "start2.rss-kb", rss(app.pid()));
            assertEquals(h1, rows(url, "SELECT installed_rank, version, checksum, success FROM flyway_schema_history ORDER BY installed_rank", 4));
            report(svc, pre + "restart.history-identical", true);
            graphqlChecks(svc, pre + "start2.", url, jwt, false);
            report(svc, pre + "start2.log-summary", logSummary(log2, jwt, dbPw));
            report(svc, pre + "stop2.exit-code", stop());
            report(svc, pre + "result", (degraded ? "PASS-DEGRADED startup with GraphQL disabled (validates Flyway/Hibernate/Redis/Kafka wiring only)" : "PASS real executable JAR startup (dependencies as listed above)"));
        } finally {
            if (app != null && app.isAlive()) {
                app.destroyForcibly();
            }
            if (sellerStub != null) {
                sellerStub.stop(0);
                sellerStub = null;
            }
        }
    }

    // ---------- representative GraphQL checks against the running executable JAR ----------

    private JsonNode gql(String query, String bearer) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("query", query))));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), "GraphQL HTTP status");
        return JSON.readTree(r.body());
    }

    private static JsonNode ok(JsonNode resp, String what) {
        assertTrue(resp.path("errors").isMissingNode(), what + " returned GraphQL errors: " + resp.path("errors").findValuesAsText("message"));
        return resp.path("data");
    }

    private static void exec(String url, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(url, OwnedMySqlContainer.USER, OwnedMySqlContainer.password());
                Statement st = c.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    private static String token(String jwtSecret, long userId) {
        return io.jsonwebtoken.Jwts.builder().subject("synthetic-" + userId + "@example.test").claim("userId", userId)
                .claim("roles", List.of("ROLE_BUYER"))
                .expiration(new java.util.Date(System.currentTimeMillis() + 3_600_000))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8))).compact();
    }

    /** GraphQL stays enabled. Synthetic rows are written to the owned database only; responses are checked for data AND errors. */
    private void graphqlChecks(String svc, String pre, String url, String jwtSecret, boolean seed) throws Exception {
        var typename = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"{ __typename }\"}")).build(), HttpResponse.BodyHandlers.ofString());
        report(svc, pre + "graphql-endpoint-http", typename.statusCode());
        switch (svc) {
            case "seller-service" -> {
                if (seed) {
                    exec(url, "INSERT INTO seller_profiles (user_id, store_name, description, created_at) VALUES (501, 'Synthetic Store', 'synthetic', NOW())");
                }
                String id = scalar(url, "SELECT id FROM seller_profiles WHERE user_id = 501");
                var d = ok(gql("{ seller(id: " + id + ") { id userId storeName active createdAt } sellers { id } }", null), "seller query");
                assertEquals("501", d.path("seller").path("userId").asText());
                assertTrue(d.path("seller").path("active").asBoolean());
                report(svc, pre + "graphql-data", "seller{userId,storeName,active} OK, sellers=" + d.path("sellers").size());
            }
            case "review-service" -> {
                if (seed) {
                    exec(url, "INSERT INTO reviews (user_id, product_id, rating, comment, created_at) VALUES (601, 9, 4, NULL, NOW())");
                }
                String id = scalar(url, "SELECT id FROM reviews WHERE user_id = 601");
                var d = ok(gql("{ review(id: " + id + ") { id productId userId rating comment createdAt } reviewsByProduct(productId: 9) { id productId } }", null), "review query");
                assertEquals("9", d.path("review").path("productId").asText());
                assertEquals("601", d.path("review").path("userId").asText());
                assertTrue(d.path("review").path("comment").isNull());
                report(svc, pre + "graphql-data", "review{productId,userId,null comment} OK, byProduct=" + d.path("reviewsByProduct").size());
            }
            case "cart-service" -> {
                if (seed) {
                    exec(url, "INSERT INTO carts (user_id, updated_at) VALUES (701, NOW())");
                    exec(url, "INSERT INTO cart_items (cart_id, product_id, quantity) SELECT id, 9, 3 FROM carts WHERE user_id = 701");
                }
                String tk = token(jwtSecret, 701);
                for (int i = 1; i <= 2; i++) { // second call is served from Redis
                    var d = ok(gql("{ getCart { id userId updatedAt items { id productId quantity } } }", tk), "getCart #" + i);
                    assertEquals("701", d.path("getCart").path("userId").asText());
                    assertEquals("9", d.path("getCart").path("items").get(0).path("productId").asText());
                    assertEquals(3, d.path("getCart").path("items").get(0).path("quantity").asInt());
                }
                report(svc, pre + "graphql-data", "getCart{userId,items{productId,quantity}} OK, DB then Redis-cached");
                var anon = gql("{ getCart { id } }", null);
                report(svc, pre + "graphql-anonymous-getCart-has-errors", anon.has("errors"));
                assertTrue(anon.has("errors"));
            }
            case "catalog-service" -> {
                if (seed) {
                    exec(url, "INSERT INTO categories (name, description, created_at) VALUES ('Synthetic', 'synthetic', NOW())");
                    exec(url, "INSERT INTO products (seller_id, category_id, name, description, price, quantity, created_at) "
                            + "SELECT 801, id, 'Synthetic Plush', 'synthetic', 9.99, 5, NOW() FROM categories WHERE name = 'Synthetic'");
                    exec(url, "INSERT INTO product_images (product_id, url) SELECT id, 'https://example.test/a.png' FROM products WHERE name = 'Synthetic Plush'");
                }
                String id = scalar(url, "SELECT id FROM products WHERE name = 'Synthetic Plush'");
                for (int i = 1; i <= 2; i++) { // second call is served from Redis
                    var d = ok(gql("{ product(id: " + id + ") { id sellerId name price quantity category { name } images { url } } categories { id name } }", null), "product #" + i);
                    assertEquals("801", d.path("product").path("sellerId").asText());
                    assertEquals("Synthetic", d.path("product").path("category").path("name").asText());
                    assertEquals("https://example.test/a.png", d.path("product").path("images").get(0).path("url").asText());
                    assertEquals(1, d.path("categories").size());
                }
                report(svc, pre + "graphql-data", "product{sellerId,category,images} + categories OK, DB then Redis-cached");
            }
            default -> report(svc, pre + "graphql-data", "no representative query defined for this service in this task");
        }
    }

    // ---------- helpers ----------

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private long start(Path jar, Map<String, String> env, Path log) throws Exception {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        assertEquals("21", System.getProperty("java.specification.version"));
        ProcessBuilder pb = new ProcessBuilder(java, "-Xmx256m", "-jar", jar.toString());
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.directory(OUT.toFile());
        pb.redirectErrorStream(true).redirectOutput(log.toFile());
        long t0 = System.nanoTime();
        app = pb.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        while (System.nanoTime() < deadline) {
            assertTrue(app.isAlive(), "application exited during startup (exit " + exitOrNA() + "); see sanitized log summary");
            try {
                var r = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                        .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200 && "UP".equals(JSON.readTree(r.body()).path("status").asText())) {
                    return (System.nanoTime() - t0) / 1_000_000;
                }
            } catch (IOException ignored) {
                // not yet
            }
            Thread.sleep(500);
        }
        throw new AssertionError("not healthy within 180 s");
    }

    private String exitOrNA() {
        return app.isAlive() ? "running" : String.valueOf(app.exitValue());
    }

    private String health() throws Exception {
        var r = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        return r.statusCode() + " " + JSON.readTree(r.body()).path("status").asText();
    }

    private int stop() throws Exception {
        app.destroy();
        if (!app.waitFor(30, TimeUnit.SECONDS)) {
            app.destroyForcibly();
            throw new AssertionError("did not stop within 30 s");
        }
        return app.exitValue();
    }

    private static String flywayLines(String t) {
        List<String> out = new ArrayList<>();
        for (String l : t.split("\n")) {
            if (l.contains("Successfully applied") || l.contains("No migration necessary") || l.contains("Successfully validated")) {
                out.add(l.replaceAll("^.*DbMigrate\\s*:\\s*|^.*DbValidate\\s*:\\s*", "").replaceAll("schema `[^`]*`", "schema"));
            }
        }
        return out.toString();
    }

    /** Counts and logger names only; no message bodies beyond a short prefix, secrets asserted absent. */
    private static String logSummary(Path log, String... secrets) throws IOException {
        String text = Files.readString(log);
        for (String s : secrets) {
            assertFalse(text.contains(s), "log must not contain a secret value");
        }
        Map<String, Integer> warn = new TreeMap<>(), error = new TreeMap<>();
        Pattern p = Pattern.compile(" (WARN|ERROR) \\d+ --- \\[[^\\]]*\\] \\[[^\\]]*\\] (\\S+)\\s*: (.{0,110})");
        for (String l : text.split("\n")) {
            Matcher m = p.matcher(l);
            if (m.find()) {
                (m.group(1).equals("WARN") ? warn : error).merge(m.group(2) + ": " + m.group(3).replaceAll("\\d+", "#"), 1, Integer::sum);
            }
        }
        return "WARN=" + warn + " ERROR=" + error;
    }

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

    private static String rss(long pid) throws Exception {
        Process p = new ProcessBuilder("/bin/ps", "-o", "rss=", "-p", String.valueOf(pid)).start();
        String o = new String(p.getInputStream().readAllBytes()).trim();
        p.waitFor();
        return o;
    }

    /** Listening TCP sockets of the process, for the report only: lsof where macOS has it, ss on Linux. */
    private static String listeners(long pid) throws Exception {
        boolean lsof = java.nio.file.Files.isExecutable(java.nio.file.Path.of("/usr/sbin/lsof"));
        Process p = (lsof
                ? new ProcessBuilder("/usr/sbin/lsof", "-nP", "-a", "-iTCP", "-sTCP:LISTEN", "-p", String.valueOf(pid))
                : new ProcessBuilder("ss", "-H", "-ltnp")).start();
        String o = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        return (lsof
                ? o.lines().skip(1).map(l -> l.substring(l.indexOf("TCP")))
                : o.lines().filter(l -> l.contains("pid=" + pid + ",")).map(l -> "TCP " + l.split("\\s+")[3] + " (LISTEN)"))
                .toList().toString();
    }
}
