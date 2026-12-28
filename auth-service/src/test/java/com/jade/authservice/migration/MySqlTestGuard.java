package com.jade.authservice.migration;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Safety guard for the dedicated MySQL integration-test path. It is independent of (and does not
 * relax) any H2 test guard: it only ever accepts a datasource that points at a container owned by
 * this JVM, on a loopback host, with the exact mapped port and an {@code authit_} scratch database.
 * Messages name properties and never include passwords or full credentialed URLs.
 */
final class MySqlTestGuard {

    static final String DB_PREFIX = "authit_";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");
    private static final Pattern URL = Pattern.compile(
            "^jdbc:mysql://([^:/?]+):(\\d+)/([A-Za-z0-9_]+)(\\?[^@]*)?$");
    private static final Pattern DB_NAME = Pattern.compile("^" + DB_PREFIX + "[a-z0-9_]{6,40}$");

    private MySqlTestGuard() {
    }

    /** Pure validation of what the datasource would connect to. Throws before any connection. */
    static void verifyTarget(String url, String username, String expectedHost, int expectedPort,
            String expectedUser) {
        if (url == null || url.isBlank()) {
            throw reject("spring.datasource.url is missing");
        }
        Matcher m = URL.matcher(url);
        if (!m.matches()) {
            throw reject("datasource URL is not a plain jdbc:mysql://host:port/database URL");
        }
        String host = m.group(1);
        int port = Integer.parseInt(m.group(2));
        if (!LOOPBACK.contains(host) && !host.equals(expectedHost)) {
            throw reject("datasource host is not the owned container host");
        }
        if (port != expectedPort) {
            throw reject("datasource port does not equal the owned container's mapped port");
        }
        if (!DB_NAME.matcher(m.group(3)).matches()) {
            throw reject("datasource database name is not an isolated " + DB_PREFIX + "* scratch database");
        }
        if (username == null || !username.equals(expectedUser)) {
            throw reject("datasource username is not the owned container's synthetic user");
        }
    }

    private static IllegalStateException reject(String reason) {
        return new IllegalStateException("MySQL test guard refused the configuration: " + reason);
    }
}
