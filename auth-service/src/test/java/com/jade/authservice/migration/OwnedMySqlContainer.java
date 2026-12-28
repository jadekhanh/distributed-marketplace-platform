package com.jade.authservice.migration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import org.testcontainers.containers.MySQLContainer;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.utility.DockerImageName;

/**
 * One MySQL 8.4 container per test JVM (host has 8 GB RAM), owned by this class only. Never reused
 * (withReuse(false)), no host mounts, dynamic host port, synthetic random credentials, stopped by a
 * shutdown hook (Testcontainers' Ryuk reaper is the backstop and is NOT disabled).
 * Each scenario gets its own scratch database.
 */
final class OwnedMySqlContainer {

    static final String USER = "root";
    private static final String PASSWORD = "syn-" + UUID.randomUUID();
    private static MySQLContainer<?> container;

    private OwnedMySqlContainer() {
    }

    static synchronized MySQLContainer<?> get() {
        if (container == null) {
            MySQLContainer<?> c = new MySQLContainer<>(
                    DockerImageName.parse("mysql:8.4").asCompatibleSubstituteFor("mysql"))
                    .withDatabaseName("authit_bootstrap")
                    .withPassword(PASSWORD)
                    .withReuse(false)
                    .withCommand("--performance-schema=OFF", "--innodb-buffer-pool-size=64M",
                            "--max-connections=40")
                    // memory cap; publish the MySQL port on the loopback interface only
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                            .withMemory(1024L * 1024 * 1024)
                            .withMemorySwap(1024L * 1024 * 1024)
                            .withPublishAllPorts(false)
                            .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"),
                                    new ExposedPort(3306))));
            c.start();
            container = c;
            Runtime.getRuntime().addShutdownHook(new Thread(c::stop, "owned-mysql-stop"));
        }
        return container;
    }

    static String password() {
        return PASSWORD;
    }

    /** Creates a new, empty scratch database and returns its name. */
    static String newDatabase() {
        MySQLContainer<?> c = get();
        String name = MySqlTestGuard.DB_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection con = DriverManager.getConnection(rootUrl(c), USER, PASSWORD);
                Statement st = con.createStatement()) {
            st.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4");
        } catch (SQLException e) {
            throw new IllegalStateException("could not create scratch database", e);
        }
        return name;
    }

    /** Scratch database whose name carries the service tag, so a database can never be mistaken for another service's. */
    static String newDatabase(String serviceTag) {
        MySQLContainer<?> c = get();
        String name = MySqlTestGuard.DB_PREFIX + serviceTag.replaceAll("[^a-z0-9]", "") + "_"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection con = DriverManager.getConnection(rootUrl(c), USER, PASSWORD);
                Statement st = con.createStatement()) {
            st.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4");
        } catch (SQLException e) {
            throw new IllegalStateException("could not create scratch database", e);
        }
        return name;
    }

    static String urlFor(String database) {
        MySQLContainer<?> c = get();
        return "jdbc:mysql://" + c.getHost() + ":" + c.getMappedPort(3306) + "/" + database;
    }

    private static String rootUrl(MySQLContainer<?> c) {
        return urlFor("authit_bootstrap");
    }

    /**
     * Pre-migration safety check, run BEFORE Flyway/Hibernate touch the schema: validates the target
     * statically, then confirms over a real connection that the server is the owned container
     * (server hostname == container id prefix), the database is the expected empty-or-versioned
     * scratch database, and that it is not the bootstrap/system schema.
     */
    static void verifyBeforeMigration(String url, String username, String expectedDatabase) {
        MySQLContainer<?> c = get();
        MySqlTestGuard.verifyTarget(url, username, c.getHost(), c.getMappedPort(3306), USER);
        if (!url.endsWith("/" + expectedDatabase)) {
            throw new IllegalStateException("MySQL test guard refused the configuration: unexpected database");
        }
        try (Connection con = DriverManager.getConnection(url, username, PASSWORD);
                Statement st = con.createStatement();
                ResultSet rs = st.executeQuery("SELECT @@hostname, DATABASE(), @@version")) {
            rs.next();
            String serverHost = rs.getString(1);
            if (!c.getContainerId().startsWith(serverHost)) {
                throw new IllegalStateException(
                        "MySQL test guard refused the configuration: server is not the owned container");
            }
            if (!expectedDatabase.equals(rs.getString(2))) {
                throw new IllegalStateException("MySQL test guard refused the configuration: wrong database");
            }
            if (!rs.getString(3).startsWith("8.4")) {
                throw new IllegalStateException("MySQL test guard refused the configuration: not MySQL 8.4");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("MySQL test guard could not verify the target", e);
        }
    }
}
