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
import org.egovframe.boot.security.userdetails.util.EgovUserDetailsHelper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.util.pattern.PatternParseException;
import tools.jackson.databind.json.JsonMapper;

import java.security.Principal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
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

        @GetMapping({"/public/reports/latest", "/public/drafts/{id}", "/review/{id}", "/archive/{id}"})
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
            var mvc = securityMvc(context);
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
            addPolicyUsers(jdbc, context.getBean(PasswordEncoder.class));
            var mvc = securityMvc(context);
            var source = context.getBean(EgovReloadableFilterInvocationSecurityMetadataSource.class);
            var editor = login(mvc, "editor");
            var approver = login(mvc, "approver");

            // 편집자는 ROLE_EDITOR > ROLE_READER > ROLE_VIEWER 계층으로 초안을 읽습니다.
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1");

            setReviewAndDraftRoles(jdbc, "ROLE_VIEWER", "ROLE_APPROVER");
            source.reload();
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
            expectAccess(mvc, approver, "approver", "/public/drafts/1", "/review/7");

            setReviewAndDraftRoles(jdbc, "ROLE_APPROVER", "ROLE_VIEWER");
            source.reload();
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1");
        });
    }

    @Test
    void reloadReadsOnlyCommittedPolicyChangesFromAnotherConnection() {
        withPolicies.withPropertyValues("org.egovframe.security.csrf=true").run(context -> {
            var db = context.getBean("dataSource", EmbeddedDatabase.class);
            var jdbc = new JdbcTemplate(db);
            addPolicyUsers(jdbc, context.getBean(PasswordEncoder.class));
            var mvc = securityMvc(context);
            var source = context.getBean(EgovReloadableFilterInvocationSecurityMetadataSource.class);
            var editor = login(mvc, "editor");
            var approver = login(mvc, "approver");

            // DB에는 변경을 확정했지만 재적재 전의 두 세션은 기존 정책을 사용합니다.
            setReviewAndDraftRoles(jdbc, "ROLE_VIEWER", "ROLE_APPROVER");
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1");

            // 편집 연결에서 변경을 되돌리는 동안 별도 연결의 재적재는 직전 커밋만 읽어야 합니다.
            try (var connection = db.getConnection()) {
                connection.setAutoCommit(false);
                var pending = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                setReviewAndDraftRoles(pending, "ROLE_APPROVER", "ROLE_VIEWER");
                source.reload();
                expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
                expectAccess(mvc, approver, "approver", "/public/drafts/1", "/review/7");

                connection.rollback();
                source.reload();
                expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
                expectAccess(mvc, approver, "approver", "/public/drafts/1", "/review/7");

                setReviewAndDraftRoles(pending, "ROLE_APPROVER", "ROLE_VIEWER");
                connection.commit();
            }
            source.reload();
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1");
        });
    }

    @Test
    void reloadInPolicyTransactionPublishesOnlyAfterCommit() {
        withPolicies.withPropertyValues("org.egovframe.security.csrf=true").run(context -> {
            var db = context.getBean("dataSource", EmbeddedDatabase.class);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(db));
            var jdbc = new JdbcTemplate(db);
            addPolicyUsers(jdbc, context.getBean(PasswordEncoder.class));
            var mvc = securityMvc(context);
            var source = context.getBean(EgovReloadableFilterInvocationSecurityMetadataSource.class);
            var editor = login(mvc, "editor");
            var approver = login(mvc, "approver");
            Runnable expectOriginalPolicy = () -> assertAll(
                    () -> expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7"),
                    () -> expectAccess(mvc, approver, "approver", "/review/7", "/public/drafts/1"));

            // 아직 재적재하지 않은 변경이 있으면 롤백 직후 잘못 실행한 재적재도 구별할 수 있습니다.
            jdbc.update("UPDATE secured_resources_role SET authority = 'ROLE_APPROVER' WHERE resource_id = 3");
            transactions.executeWithoutResult(status -> {
                setReviewAndDraftRoles(jdbc, "ROLE_VIEWER", "ROLE_APPROVER");
                source.reload();
                expectOriginalPolicy.run();
                status.setRollbackOnly();
            });
            expectOriginalPolicy.run();

            transactions.executeWithoutResult(status -> {
                // 요청 시점의 중간값이 아니라 커밋 시점에 확정된 두 규칙을 반영해야 합니다.
                EgovUserDetailsHelper.reloadSecurityMetadata(source);
                setReviewAndDraftRoles(jdbc, "ROLE_VIEWER", "ROLE_APPROVER");
                expectOriginalPolicy.run();
            });
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
            expectAccess(mvc, approver, "approver", "/public/drafts/1", "/review/7");
        });
    }

    @Test
    void failedReloadKeepsLastSuccessfulRulesUntilCorrectedPolicyIsApplied() {
        withPolicies.withPropertyValues("org.egovframe.security.csrf=true").run(context -> {
            var db = context.getBean("dataSource", EmbeddedDatabase.class);
            var jdbc = new JdbcTemplate(db);
            var encoder = context.getBean(PasswordEncoder.class);
            jdbc.update("INSERT INTO users (user_id, password, enabled) VALUES ('editor', ?, true)",
                    encoder.encode("test-password"));
            var mvc = securityMvc(context);
            var source = context.getBean(EgovReloadableFilterInvocationSecurityMetadataSource.class);
            var editor = login(mvc, "editor");

            // 기동 시점의 권한과 마지막으로 적용된 권한을 구별합니다.
            setReviewAndDraftRoles(jdbc, "ROLE_VIEWER", "ROLE_APPROVER");
            source.reload();
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");

            setReviewAndDraftRoles(jdbc, "ROLE_APPROVER", "ROLE_VIEWER");
            jdbc.execute("ALTER TABLE secured_resources_role RENAME TO offline_roles");
            assertThrows(DataAccessException.class, source::reload);
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");

            // 변경된 규칙을 먼저 읽고 마지막 경로의 해석에 실패해도 일부만 반영되면 안 됩니다.
            jdbc.execute("ALTER TABLE offline_roles RENAME TO secured_resources_role");
            new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(status -> {
                jdbc.update("INSERT INTO secured_resources VALUES (4, '/archive/{id', 'url', 4)");
                jdbc.update("INSERT INTO secured_resources_role VALUES (4, 'ROLE_APPROVER')");
                source.reload();
            });
            // 커밋 후 재적재가 실패해도 DB 변경은 남고 기존 로그인 세션의 권한은 유지됩니다.
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
            assertThrows(PatternParseException.class, source::reload);
            expectAccess(mvc, editor, "editor", "/review/7", "/public/drafts/1");
            mvc.perform(get("/archive/7").session(editor))
                    .andExpect(status().isOk()).andExpect(content().string("editor"));
            mvc.perform(get("/public/drafts/1").accept(MediaType.APPLICATION_JSON))
                    .andExpect(status().isUnauthorized());

            jdbc.update("UPDATE secured_resources SET resource_pattern = '/archive/{id}' WHERE resource_id = 4");
            EgovUserDetailsHelper.reloadSecurityMetadata(source);
            expectAccess(mvc, editor, "editor", "/public/drafts/1", "/review/7");
            mvc.perform(get("/archive/7").session(editor))
                    .andExpect(status().isForbidden()).andExpect(forwardedUrl("/accessDenied"));
        });
    }

    private static MockMvc securityMvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static void addPolicyUsers(JdbcTemplate jdbc, PasswordEncoder encoder) {
        for (String user : List.of("editor", "approver")) {
            jdbc.update("INSERT INTO users (user_id, password, enabled) VALUES (?, ?, true)",
                    user, encoder.encode("test-password"));
        }
        jdbc.update("INSERT INTO authorities VALUES ('approver', 'ROLE_APPROVER')");
    }

    private static void setReviewAndDraftRoles(JdbcTemplate jdbc, String review, String draft) {
        jdbc.update("UPDATE secured_resources_role SET authority = ? WHERE resource_id = 2", review);
        jdbc.update("UPDATE secured_resources_role SET authority = ? WHERE resource_id = 3", draft);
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
