package org.egovframe.boot.security;

import java.security.Principal;
import java.util.List;

import org.egovframe.boot.security.bean.EgovReloadableFilterInvocationSecurityMetadataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringJUnitWebConfig(EgovSecurityConfigurationTest.Application.class)
@TestPropertySource(properties = {"Globals.Auth=security", "org.egovframe.security.csrf=true",
        "org.egovframe.security.request-matcher-type=url", EgovSecurityConfigurationTest.USERS,
        "org.egovframe.security.sql-hierarchical-roles=select child_role as child, parent_role as parent from roles_hierarchy"})
class EgovSecurityConfigurationTest {
    static final String USERS = "org.egovframe.security.jdbc-users-by-username-query="
            + "select user_id, password, enabled from users where user_id = ?";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @RestController
    static class Application {
        @Bean(destroyMethod = "shutdown")
        @Primary
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true).addScript("classpath:security.sql").build();
        }

        @GetMapping("/public/form")
        String form(CsrfToken token) {
            return token.getToken();
        }

        @GetMapping({"/public/drafts/{id}", "/review/{id}"})
        String document(Principal principal) {
            return principal.getName();
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void configure(@Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void databaseRuleOverridesPublicPathWithoutChangingBrowserLogin() throws Exception {
        mvc.perform(get("/app/public/drafts/1").contextPath("/app").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("Location"));
        mvc.perform(get("/app/public/drafts/1").contextPath("/app").accept(MediaType.ALL))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/app/login"));
    }

    @Test
    @WithMockUser(roles = "EDITOR")
    void inheritedRoleDoesNotGrantUnrelatedRegexRule() throws Exception {
        mvc.perform(get("/app/public/drafts/1").contextPath("/app"))
                .andExpect(status().isOk()).andExpect(content().string("user"));
        mvc.perform(get("/app/review/7").contextPath("/app").servletPath("/review/7"))
                .andExpect(status().isForbidden()).andExpect(forwardedUrl("/accessDenied"));
    }

    private String csrf(MockHttpSession session) throws Exception {
        return mvc.perform(get("/public/form").session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static void addUser(JdbcTemplate jdbc, String user, String hash, String role) {
        jdbc.update("insert into users values (?, ?, true)", user, hash);
        jdbc.update("insert into authorities values (?, ?)", user, role);
    }

    @Test
    void loginReloadAndLogoutStayBoundToTheirSession(@Autowired EmbeddedDatabase db,
            @Autowired PasswordEncoder encoder, @Autowired EgovReloadableFilterInvocationSecurityMetadataSource source)
            throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(db);
        addUser(jdbc, "writer", encoder.encode("sample"), "ROLE_EDITOR");
        MockHttpSession other = new MockHttpSession();
        MockHttpSession form = new MockHttpSession();
        String token = csrf(form);
        mvc.perform(post("/loginProcess").session(form)).andExpect(status().isForbidden())
                .andExpect(forwardedUrl("/csrfAccessDenied"));
        MockHttpSession loggedIn = (MockHttpSession) mvc.perform(post("/loginProcess").session(form)
                        .param("_csrf", token).param("username", "writer").param("password", "sample"))
                .andExpect(status().is3xxRedirection()).andReturn().getRequest().getSession(false);
        mvc.perform(get("/public/drafts/1").session(loggedIn)).andExpect(status().isOk())
                .andExpect(content().string("writer"));
        mvc.perform(get("/public/drafts/1").session(other).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/logout").session(loggedIn).param("_csrf", csrf(other)))
                .andExpect(status().isForbidden()).andExpect(forwardedUrl("/csrfAccessDenied"));
        mvc.perform(get("/public/drafts/1").session(loggedIn)).andExpect(content().string("writer"));
        try {
            jdbc.update("update secured_resources_role set authority = 'ROLE_APPROVER' where resource_id = 1");
            source.reload();
            mvc.perform(get("/public/drafts/1").session(loggedIn)).andExpect(status().isForbidden())
                    .andExpect(forwardedUrl("/accessDenied"));
        } finally {
            jdbc.update("update secured_resources_role set authority = 'ROLE_VIEWER' where resource_id = 1");
            source.reload();
        }
        mvc.perform(post("/logout").session(loggedIn).param("_csrf", csrf(loggedIn)))
                .andExpect(status().is3xxRedirection());
        assertTrue(loggedIn.isInvalid());
        assertFalse(other.isInvalid());
    }

    @Test
    void idSaltProviderAndDefaultHierarchySupportMultipleRoles() {
        new WebApplicationContextRunner().withUserConfiguration(Application.class)
                .withPropertyValues("Globals.Auth=security", USERS, "org.egovframe.security.hash=egov-sha256",
                        "org.egovframe.security.request-matcher-type=url")
                .run(context -> {
                    var encoder = context.getBean(EgovIdSaltSha256PasswordEncoder.class);
                    addUser(new JdbcTemplate(context.getBean(EmbeddedDatabase.class)), "admin",
                            encoder.encode("sample", "admin"), "ROLE_ADMIN");
                    var admin = context.getBean(AuthenticationManager.class).authenticate(
                            UsernamePasswordAuthenticationToken.unauthenticated("admin", "sample"));
                    var hierarchy = context.getBean(RoleHierarchy.class);
                    var request = new RequestAuthorizationContext(new MockHttpServletRequest());
                    var read = new EgovMultipleRoleAuthorizationManager(List.of("ROLE_OTHER", "ROLE_USER"), hierarchy);
                    var approve = new EgovMultipleRoleAuthorizationManager(List.of("ROLE_APPROVER"), hierarchy);
                    assertTrue(read.authorize(() -> admin, request).isGranted());
                    assertFalse(approve.authorize(() -> admin, request).isGranted());
                });
    }
}
