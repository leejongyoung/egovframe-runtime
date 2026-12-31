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
package org.egovframe.boot.security;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.egovframe.boot.security.bean.EgovReloadableFilterInvocationSecurityMetadataSource;
import org.egovframe.boot.security.userdetails.EgovUserDetails;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.security.Principal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EgovSecurityConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @RestController
    static class Application {

        @GetMapping("/public/form")
        String form(HttpServletRequest request) {
            return ((CsrfToken) request.getAttribute(CsrfToken.class.getName())).getToken();
        }

        @GetMapping({"/public/reports/latest", "/public/drafts/{id}", "/review/{id}"})
        String report(Principal principal) {
            return principal.getName();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PolicyDatabase {

        @Bean(destroyMethod = "shutdown")
        @Primary
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                    .addScript("classpath:security.sql").build();
        }
    }

    private final WebApplicationContextRunner application = new WebApplicationContextRunner()
            .withUserConfiguration(Application.class)
            .withPropertyValues("Globals.Auth=security");

    private final WebApplicationContextRunner withPolicies = application.withUserConfiguration(PolicyDatabase.class)
            .withPropertyValues("org.egovframe.security.request-matcher-type=ant",
                    "org.egovframe.security.sql-hierarchical-roles=SELECT child_role AS child, parent_role AS parent FROM roles_hierarchy");

    @Test
    void defaultHierarchyGrantsTransitiveRolesButNotHigherRoles() {
        application.withPropertyValues("org.egovframe.security.sql-roles-and-url=SELECT '/admin' AS url, 'ROLE_ADMIN' AS authority")
                .run(context -> {
                    var hierarchy = context.getBean(RoleHierarchy.class);
                    var request = new RequestAuthorizationContext(new MockHttpServletRequest("GET", "/reports"));
                    var admin = UsernamePasswordAuthenticationToken.authenticated("admin", null,
                            AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
                    var user = UsernamePasswordAuthenticationToken.authenticated("user", null,
                            AuthorityUtils.createAuthorityList("ROLE_USER"));
                    var read = new EgovMultipleRoleAuthorizationManager(List.of("ROLE_EDITOR", "ROLE_ANONYMOUS"), hierarchy);
                    var manage = new EgovMultipleRoleAuthorizationManager(List.of("ROLE_EDITOR", "ROLE_ADMIN"), hierarchy);

                    assertTrue(read.authorize(() -> admin, request).isGranted());
                    assertFalse(manage.authorize(() -> user, request).isGranted());
                });
    }

    @Test
    void databasePolicyOverridesPublicPathsAndReloadsForExistingSession() {
        withPolicies.withPropertyValues("org.egovframe.security.csrf=true").run(context -> {
            var jdbc = new JdbcTemplate(context.getBean("dataSource", EmbeddedDatabase.class));
            var encoder = assertInstanceOf(BCryptPasswordEncoder.class, context.getBean(PasswordEncoder.class));
            jdbc.update("INSERT INTO users (user_id, password, enabled) VALUES ('editor', ?, true)", encoder.encode("test-password"));
            var mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
            String report = "/public/reports/latest";
            mvc.perform(get(report)).andExpect(status().is3xxRedirection());
            mvc.perform(post("/loginProcess")).andExpect(status().isForbidden()).andExpect(forwardedUrl("/csrfAccessDenied"));

            var session = login(mvc, "editor");
            mvc.perform(get(report).session(session)).andExpect(status().isOk()).andExpect(content().string("editor"));

            jdbc.update("UPDATE secured_resources_role SET authority = 'ROLE_APPROVER' WHERE resource_id = 1");
            context.getBean(EgovReloadableFilterInvocationSecurityMetadataSource.class).reload();
            mvc.perform(get(report).session(session)).andExpect(status().isForbidden()).andExpect(forwardedUrl("/accessDenied"));
        });
    }

    @Test
    void reloadSwapsPathAndRegexPermissionsForTwoSignedInUsers() {
        withPolicies.withPropertyValues("org.egovframe.security.csrf=true").run(context -> {
            var jdbc = new JdbcTemplate(context.getBean("dataSource", EmbeddedDatabase.class));
            var encoder = context.getBean(PasswordEncoder.class);
            for (String user : List.of("editor", "approver")) {
                jdbc.update("INSERT INTO users (user_id, password, enabled) VALUES (?, ?, true)",
                        user, encoder.encode("test-password"));
            }
            jdbc.update("INSERT INTO authorities VALUES ('approver', 'ROLE_APPROVER')");
            var mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
            var source = context.getBean(EgovReloadableFilterInvocationSecurityMetadataSource.class);
            var editor = login(mvc, "editor");
            var approver = login(mvc, "approver");

            // 편집자는 ROLE_EDITOR > ROLE_READER > ROLE_VIEWER 계층으로 초안을 읽습니다.
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1");

            jdbc.update("UPDATE secured_resources_role SET authority = 'ROLE_VIEWER' WHERE resource_id = 2");
            jdbc.update("UPDATE secured_resources_role SET authority = 'ROLE_APPROVER' WHERE resource_id = 3");
            source.reload();
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
            expectAccess(mvc, approver, "approver", "/public/drafts/1", "/review/7");

            jdbc.update("UPDATE secured_resources_role SET authority = 'ROLE_APPROVER' WHERE resource_id = 2");
            jdbc.update("UPDATE secured_resources_role SET authority = 'ROLE_VIEWER' WHERE resource_id = 3");
            source.reload();
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1");
        });
    }

    private static MockHttpSession login(MockMvc mvc, String user) throws Exception {
        var form = mvc.perform(get("/public/form")).andExpect(status().isOk()).andReturn();
        var login = mvc.perform(post("/loginProcess")
                        .session((MockHttpSession) form.getRequest().getSession(false))
                        .param("_csrf", form.getResponse().getContentAsString())
                        .param("username", user).param("password", "test-password"))
                .andExpect(status().is3xxRedirection()).andReturn();
        return (MockHttpSession) login.getRequest().getSession(false);
    }

    private static void expectAccess(MockMvc mvc, MockHttpSession session, String user,
            String allowed, String denied) throws Exception {
        mvc.perform(get("/app" + allowed).contextPath("/app").servletPath(allowed).session(session))
                .andExpect(status().isOk()).andExpect(content().string(user));
        mvc.perform(get("/app" + denied).contextPath("/app").servletPath(denied).session(session))
                .andExpect(status().isForbidden()).andExpect(forwardedUrl("/accessDenied"));
    }

    @Test
    void idSaltProviderAuthenticatesJdbcUserOnlyWithMatchingUserId() {
        withPolicies.withPropertyValues("org.egovframe.security.hash=egov-sha256").run(context -> {
            var jdbc = new JdbcTemplate(context.getBean("dataSource", EmbeddedDatabase.class));
            var encoder = assertInstanceOf(EgovIdSaltSha256PasswordEncoder.class, context.getBean(PasswordEncoder.class));
            var manager = context.getBean(AuthenticationManager.class);
            jdbc.update("INSERT INTO users (user_id, password, enabled) VALUES ('editor', ?, true)",
                    encoder.encode("test-password", "other"));
            assertThrows(BadCredentialsException.class, () -> manager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated("editor", "test-password")));

            jdbc.update("UPDATE users SET password = ? WHERE user_id = 'editor'", encoder.encode("test-password", "editor"));
            var result = manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated("editor", "test-password"));
            assertEquals("editor", assertInstanceOf(EgovUserDetails.class, result.getPrincipal()).getUsername());
            assertTrue(AuthorityUtils.authorityListToSet(result.getAuthorities()).contains("ROLE_READER"));
        });
    }

    @Test
    void jsonExposesConfiguredPathsWithoutDerivedPatterns() {
        var properties = new EgovSecurityProperties();
        properties.setPermitAllList("/공개/**, /help");
        var mapper = JsonMapper.builder().build();
        var json = mapper.readTree(mapper.writeValueAsBytes(properties));
        assertEquals("/공개/**, /help", json.get("permitAllList").asString());
        assertFalse(json.has("permitAllPatterns"));
    }
}
