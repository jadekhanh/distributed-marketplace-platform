package com.jade.authservice.migration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

/** Docker-free negative/positive tests of the MySQL guard's static rules. */
class MySqlTestGuardTest {

    private static final int PORT = 49153;

    private static void reject(String url, String user) {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> MySqlTestGuard.verifyTarget(url, user, "localhost", PORT, "root"));
        assertFalse(e.getMessage().contains("secret") || e.getMessage().contains("@") || (!url.isEmpty() && e.getMessage().contains(url)),
                "message must not echo the URL or credentials");
    }

    @Test
    void acceptsOwnedLoopbackScratchDatabase() {
        assertDoesNotThrow(() -> MySqlTestGuard.verifyTarget(
                "jdbc:mysql://localhost:49153/authit_0123456789ab", "root", "localhost", PORT, "root"));
    }

    @Test
    void rejectsRemoteHost() {
        reject("jdbc:mysql://db.example.internal:49153/authit_0123456789ab", "root");
    }

    @Test
    void rejectsDefaultMysqlPort() {
        reject("jdbc:mysql://localhost:3306/authit_0123456789ab", "root");
    }

    @Test
    void rejectsProductionStyleDatabaseName() {
        reject("jdbc:mysql://localhost:49153/marketplace_auth", "root");
    }

    @Test
    void rejectsWrongUser() {
        reject("jdbc:mysql://localhost:49153/authit_0123456789ab", "app");
    }

    @Test
    void rejectsEmbeddedCredentialsAndNonMysqlUrls() {
        reject("jdbc:mysql://root:secret@localhost:49153/authit_0123456789ab", "root");
        reject("jdbc:h2:mem:authit_0123456789ab", "root");
        reject("", "root");
    }
}
