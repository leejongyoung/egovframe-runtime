package org.egovframe.rte.fdl.security.config;

import org.apache.commons.dbcp2.BasicDataSource;
import org.egovframe.rte.fdl.security.userdetails.jdbc.EgovJdbcUserDetailsManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * sqlHierarchicalRoles를 설정하지 않은 배포(DB 기반 role hierarchy 미사용)에서
 * 기본 역할 계층을 적용하는지 확인합니다.
 *
 * 전용 in-memory DB 사용 : 공유 "testdb" 재사용 시 컨텍스트 캐시 분리로 testdb.sql 이
 * 두 번 실행되어 "object name already exists" 발생
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {
        EgovSecurityConfigurationRoleHierarchyTest.IsolatedTestDatasource.class,
        EgovSecurityConfiguration.class,
        EgovSecurityConfigurationRoleHierarchyTest.NoHierarchyConfig.class
})
public class EgovSecurityConfigurationRoleHierarchyTest {

    @Autowired
    private EgovJdbcUserDetailsManager jdbcUserService;

    @Test
    public void testLoadUserByUsernameWorksWithoutSqlHierarchicalRoles() {
        var userRoles = jdbcUserService.loadUserByUsername("user").getAuthorities();
        assertTrue(userRoles.stream().anyMatch(role -> "ROLE_ANONYMOUS".equals(role.getAuthority())));
        assertFalse(userRoles.stream().anyMatch(role -> "ROLE_ADMIN".equals(role.getAuthority())));

        var adminRoles = jdbcUserService.loadUserByUsername("admin").getAuthorities();
        assertTrue(adminRoles.stream().anyMatch(role -> "ROLE_USER".equals(role.getAuthority())));
        assertTrue(adminRoles.stream().anyMatch(role -> "ROLE_ANONYMOUS".equals(role.getAuthority())));
    }

    @Test
    public void authorizesAnyDirectOrInheritedRole(@Autowired RoleHierarchy hierarchy) {
        var manager = new EgovMultipleRoleAuthorizationManager(List.of("ROLE_RESTRICTED", "ROLE_USER"), hierarchy);
        var context = new RequestAuthorizationContext(new MockHttpServletRequest("GET", "/sample/detail"));
        var admin = UsernamePasswordAuthenticationToken.authenticated("admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        var buyer = UsernamePasswordAuthenticationToken.authenticated("buyer", null, List.of(new SimpleGrantedAuthority("ROLE_RESTRICTED")));
        var guest = UsernamePasswordAuthenticationToken.authenticated("guest", null, List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));

        assertTrue(manager.authorize(() -> admin, context).isGranted());
        assertTrue(manager.authorize(() -> buyer, context).isGranted());
        assertFalse(manager.authorize(() -> guest, context).isGranted());
        assertFalse(manager.authorize(() -> null, context).isGranted());
    }

    @Test
    public void eccpLoginInheritsUserRole(@Autowired AuthenticationManager authenticationManager) {
        var login = UsernamePasswordAuthenticationToken.unauthenticated("admin", "1");
        var authentication = authenticationManager.authenticate(login);
        assertTrue(authentication.getAuthorities().contains(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Configuration
    static class IsolatedTestDatasource {

        @Bean(name = "dataSource")
        public DataSource dataSource() {
            BasicDataSource ds = new BasicDataSource();
            ds.setDriverClassName("org.hsqldb.jdbcDriver");
            ds.setUrl("jdbc:hsqldb:mem:rolehierarchytestdb");
            ds.setUsername("sa");
            ds.setPassword("");
            ds.setDefaultAutoCommit(true);
            ds.setPoolPreparedStatements(true);

            try (Connection conn = ds.getConnection()) {
                ScriptUtils.executeSqlScript(conn, new ClassPathResource("META-INF/testdata/testdb.sql"));
            } catch (Exception e) {
                throw new IllegalStateException("Isolated test database initialization failed", e);
            }

            return ds;
        }
    }

    @Configuration
    static class NoHierarchyConfig {

        @Bean
        @Primary
        public EgovSecurityConfig egovSecurityConfig() {
            // 계층 쿼리 없이 기본 역할 계층과 ID salt 방식의 별칭을 사용합니다.
            EgovSecurityConfig config = new EgovSecurityConfig();
            config.setId("noHierarchyConfig");
            config.setLoginUrl("/uat/uia/egovLoginUsr.do");
            config.setLoginProcessUrl("/uat/uia/actionSecurityProcess.do");
            config.setLogoutUrl("/uat/uia/actionSecurityLogout.do");
            config.setLogoutSuccessUrl("/uat/uia/egovLoginUsr.do");
            config.setLoginFailureUrl("/uat/uia/egovLoginUsr.do?login_error=1");
            config.setAccessDeniedUrl("/sec/ram/accessDenied.do");
            config.setDataSource("dataSource");
            config.setJdbcUsersByUsernameQuery(
                    "SELECT USER_ID, USER_PASSWORD AS PASSWORD, ENABLED, USER_NAME, BIRTH_DAY, SSN FROM USERS WHERE USER_ID = ?");
            config.setJdbcAuthoritiesByUsernameQuery(
                    "SELECT USER_ID, AUTHOR_CODE AS AUTHORITY FROM AUTHORITIES WHERE USER_ID = ?");
            config.setJdbcMapClass("org.egovframe.rte.fdl.security.userdetails.EgovUserDetailsMapping");
            config.setRequestMatcherType("regex");
            config.setHash("eccp");
            config.setHashBase64(true);
            config.setConcurrentMaxSessons(1);
            config.setConcurrentExpiredUrl("/EgovContent.do");
            config.setErrorIfMaximumExceeded(false);
            config.setDefaultTargetUrl("/EgovContent.do");
            config.setAlwaysUseDefaultTargetUrl(true);
            config.setSniff(true);
            config.setXframeOptions("SAMEORIGIN");
            config.setXssProtection(true);
            config.setCacheControl(false);
            config.setCsrf(false);
            config.setPermitAllList(
                    "/css/**,/js/**,/images/**,/resource/**,/public/**,/uat/uia/**,/index.do,/EgovContent.do,/sec/ram/accessDenied.do,/sale/**");
            config.setSqlRolesAndUrl(
                    "SELECT r.ROLE_PTTRN AS url, a.AUTHOR_CODE AS authority "
                            + "FROM ROLES r INNER JOIN AUTHROLES a ON r.ROLE_CODE = a.ROLE_CODE ORDER BY r.ROLE_SORT");
            // sqlHierarchicalRoles는 의도적으로 미설정 — 재현 대상 시나리오
            return config;
        }
    }

}
