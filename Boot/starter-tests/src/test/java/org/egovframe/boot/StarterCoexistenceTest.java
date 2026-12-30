package org.egovframe.boot;

import org.egovframe.boot.crypto.EgovPasswordEncoder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class StarterCoexistenceTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
    }

    @ParameterizedTest
    @ValueSource(strings = {"session", "security"})
    void discoversAllStartersAndActivatesOnlyTheSelectedAuthorizationMode(String mode) {
        EgovPasswordEncoder encoder = new EgovPasswordEncoder();
        encoder.setAlgorithm("SHA-256");
        new WebApplicationContextRunner()
                .withUserConfiguration(Application.class)
                .withPropertyValues(
                        "Globals.Auth=" + mode,
                        "org.egovframe.logging.trace.enabled=true",
                        "org.egovframe.crypto.algorithm=SHA-256",
                        "org.egovframe.crypto.algorithm-key=starter-test",
                        "org.egovframe.crypto.algorithm-key-hash=" + encoder.encryptPassword("starter-test"),
                        "org.egovframe.access.global-authen=session",
                        "org.egovframe.access.request-matcher-type=ant",
                        "org.egovframe.access.login-url=/login",
                        "org.egovframe.access.access-denied-url=/denied",
                        "org.egovframe.access.sql-authority-user=SELECT 'user1' AS userid, 'ROLE_READ' AS authority",
                        "org.egovframe.access.sql-role-and-url=SELECT 'ROLE_READ' AS authority, '/records/**' AS url",
                        "org.egovframe.security.sql-roles-and-url=SELECT '/admin' AS url, 'ROLE_ADMIN' AS authority")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasBean("egovTraceLoggingFilter")
                            .hasBean("egovEnvCryptoService").hasSingleBean(JdbcTemplate.class);
                    if (mode.equals("session")) {
                        assertThat(context).hasBean("egovAccessService").doesNotHaveBean("jdbcUserService");
                    } else {
                        assertThat(context).hasBean("jdbcUserService").doesNotHaveBean("egovAccessService");
                    }
                });
    }
}
