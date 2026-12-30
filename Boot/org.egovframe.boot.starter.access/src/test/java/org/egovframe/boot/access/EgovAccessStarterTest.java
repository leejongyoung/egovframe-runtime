/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.egovframe.boot.access;

import org.egovframe.boot.access.bean.AuthorityResourceMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EgovAccessStarterTest {

    @EnableAutoConfiguration
    @RestController
    static class Application {
        @GetMapping({"/records/{id}", "/drafts/{id}"})
        String read() {
            return "ok";
        }
    }

    private final WebApplicationContextRunner application = new WebApplicationContextRunner()
            .withUserConfiguration(Application.class)
            .withPropertyValues("org.egovframe.access.global-authen=session");

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "security")
    void doesNotRequireSessionQueriesOutsideSessionMode(String mode) {
        var runner = mode == null ? application : application.withPropertyValues("Globals.Auth=" + mode);
        runner.run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(AuthorityResourceMetadata.class);
            MockMvcBuilders.webAppContextSetup(context).build().perform(get("/records/1"))
                    .andExpect(status().isOk());
        });
    }

    @Test
    void loadsRulesAfterDatabaseInitializationAndAppliesChangesOnlyAfterReload() {
        var previousAuthorities = AuthorityResourceMetadata.getAuthorityList();
        var previousResources = AuthorityResourceMetadata.getResourceMap();
        try {
            application.withPropertyValues(
                    "Globals.Auth=session",
                    "spring.sql.init.schema-locations=classpath:access.sql",
                    "org.egovframe.access.login-url=/login",
                    "org.egovframe.access.access-denied-url=/denied",
                    "org.egovframe.access.request-matcher-type=ant",
                    "org.egovframe.access.sql-authority-user=select userid, authority from access_rules",
                    "org.egovframe.access.sql-role-and-url=select authority, url from access_rules")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
                        MockHttpSession session = new MockHttpSession();
                        session.setAttribute("loginVO", "reader");
                        session.setAttribute("accessUser", "reader");

                        mvc.perform(get("/records/1")).andExpect(redirectedUrl("/login"));
                        mvc.perform(get("/records/1").session(session)).andExpect(status().isOk());
                        mvc.perform(get("/drafts/1").session(session)).andExpect(redirectedUrl("/denied"));

                        context.getBean(JdbcTemplate.class).update(
                                "update access_rules set authority = 'ROLE_EDIT', url = '/drafts/**'");
                        mvc.perform(get("/records/1").session(session)).andExpect(status().isOk());
                        mvc.perform(get("/drafts/1").session(session)).andExpect(redirectedUrl("/denied"));

                        context.getBean(AuthorityResourceMetadata.class).reload();
                        mvc.perform(get("/records/1").session(session)).andExpect(redirectedUrl("/denied"));
                        mvc.perform(get("/drafts/1").session(session)).andExpect(status().isOk());
                    });
        } finally {
            AuthorityResourceMetadata.setAuthorityList(previousAuthorities);
            AuthorityResourceMetadata.setResourceMap(previousResources);
        }
    }
}
