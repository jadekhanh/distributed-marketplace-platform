package com.jade.authservice.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class DatabaseCredentialsValidatorTest {

    private static final String MYSQL = "jdbc:mysql://db:3306/marketplace_auth";

    private static void run(MockEnvironment env) {
        DatabaseCredentialsValidator.databasePasswordValidator(env).postProcessBeanFactory(null);
    }

    @Test
    void completeMySqlConfigurationIsAccepted() {
        assertThatCode(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "p")
                .withProperty("spring.flyway.user", "m").withProperty("spring.flyway.password", "q"))).doesNotThrowAnyException();
    }

    @Test
    void missingOrBlankUsernameOrPasswordFailsStartup() {
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.password", "p"))).hasMessageContaining("MYSQL_USER");
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", " ").withProperty("spring.datasource.password", "p")))
                .hasMessageContaining("MYSQL_USER");
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "")))
                .hasMessageContaining("MYSQL_PASSWORD");
    }

    @Test
    void aConfiguredFlywayAccountNeedsBothParts_andErrorsNeverContainTheCredentials() {
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "p")
                .withProperty("spring.flyway.user", "m").withProperty("spring.flyway.password", "")))
                .hasMessageContaining("MYSQL_MIGRATION_PASSWORD").hasMessageNotContaining("secretvalue");
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "secretvalue")
                .withProperty("spring.flyway.password", "x"))).hasMessageContaining("MYSQL_MIGRATION_USER")
                .hasMessageNotContaining("secretvalue");
    }

    @Test
    void nonMySqlDatasourcesAreNotChecked() {
        assertThatCode(() -> run(new MockEnvironment().withProperty("spring.datasource.url", "jdbc:h2:mem:t"))).doesNotThrowAnyException();
    }

    @Test
    void strictModeRejectsAMissingOrRuntimeEqualMigrationAccount() {
        MockEnvironment base = new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "p")
                .withProperty("MYSQL_REQUIRE_MIGRATION_ACCOUNT", "true");
        assertThatThrownBy(() -> run(base)).hasMessageContaining("MYSQL_MIGRATION_USER");
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "p")
                .withProperty("MYSQL_REQUIRE_MIGRATION_ACCOUNT", "true").withProperty("MYSQL_MIGRATION_USER", "m")))
                .hasMessageContaining("MYSQL_MIGRATION_PASSWORD");
        assertThatThrownBy(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "p")
                .withProperty("MYSQL_REQUIRE_MIGRATION_ACCOUNT", "true").withProperty("MYSQL_MIGRATION_USER", "u")
                .withProperty("MYSQL_MIGRATION_PASSWORD", "q"))).hasMessageContaining("must differ");
        assertThatCode(() -> run(new MockEnvironment().withProperty("spring.datasource.url", MYSQL)
                .withProperty("spring.datasource.username", "u").withProperty("spring.datasource.password", "p")
                .withProperty("MYSQL_REQUIRE_MIGRATION_ACCOUNT", "true").withProperty("MYSQL_MIGRATION_USER", "m")
                .withProperty("MYSQL_MIGRATION_PASSWORD", "q"))).doesNotThrowAnyException();
    }
}
