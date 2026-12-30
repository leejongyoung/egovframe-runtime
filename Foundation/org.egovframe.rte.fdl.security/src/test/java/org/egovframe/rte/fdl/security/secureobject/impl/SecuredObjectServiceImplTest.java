package org.egovframe.rte.fdl.security.secureobject.impl;

import org.egovframe.rte.fdl.security.config.EgovSecurityConfig;
import org.egovframe.rte.fdl.security.config.EgovSecurityConfiguration;
import org.egovframe.rte.fdl.security.config.EgovSecurityTestConfig;
import org.egovframe.rte.fdl.security.config.EgovSecurityTestDatasource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.ConfigAttribute;
import org.springframework.security.access.SecurityConfig;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ExtendWith(SpringExtension.class)
// EgovSecurityServiceTest 와 동일 컨텍스트 조합 : 컨텍스트 캐시 공유
// (다른 조합이면 같은 HSQLDB URL 에 testdb.sql 재실행 → "object name already exists")
@ContextConfiguration(classes = { EgovSecurityTestDatasource.class, EgovSecurityConfiguration.class, EgovSecurityTestConfig.class })
public class SecuredObjectServiceImplTest {

    @Autowired
    private DataSource dataSource;

    @Test
    public void testGetRolesAndUrlWithDefaultRequestMatcherType() {
        var rules = rulesFor(null, "^/sample/[0-9]+[?]view=detail$");
        assertEquals(List.of(new SecurityConfig("ROLE_USER")), rolesFor(rules, "/sample/42"));
        assertEquals(List.of(), rolesFor(rules, "/SAMPLE/42"));
        assertEquals(List.of(), rolesFor(rules, "/sample/edit"));
    }

    @Test
    public void caseInsensitiveRegexIncludesQueryString() {
        var rules = rulesFor("ciRegex", "^/sample/[0-9]+[?]view=detail$");
        assertEquals(List.of(new SecurityConfig("ROLE_USER")), rolesFor(rules, "/SAMPLE/42"));
    }

    @Test
    public void pathPatternMatchesWithinContextPath() {
        var rules = rulesFor("ant", "/sample/**");
        assertEquals(List.of(new SecurityConfig("ROLE_USER")), rolesFor(rules, "/sample/42/detail"));
        assertEquals(List.of(), rolesFor(rules, "/samples/42"));
    }

    @Test
    void interleavedRolesPreserveFirstMatchAndBothAuthorities() {
        var rules = queryRules("regex", """
                SELECT RTRIM(pattern) AS url, RTRIM(role_name) AS authority FROM (VALUES
                    (1, '^/sample/.*$', 'ROLE_USER'),
                    (2, '^/.*$', 'ROLE_OTHER'),
                    (3, '^/sample/.*$', 'ROLE_ADMIN')
                ) AS policy(position_id, pattern, role_name) ORDER BY position_id
                """);
        assertEquals(List.of(new SecurityConfig("ROLE_USER"), new SecurityConfig("ROLE_ADMIN")),
                rolesFor(rules, "/sample/42"));
        assertEquals(List.of(new SecurityConfig("ROLE_OTHER")), rolesFor(rules, "/other"));
    }

    private Map<RequestMatcher, List<ConfigAttribute>> rulesFor(String matcherType, String pattern) {
        return queryRules(matcherType, "SELECT '" + pattern + "' AS url, AUTHOR_CODE AS authority FROM AUTHROLES WHERE ROLE_CODE = 'role-detail'");
    }

    private Map<RequestMatcher, List<ConfigAttribute>> queryRules(String matcherType, String sql) {
        EgovSecurityConfig config = new EgovSecurityConfig();
        config.setRequestMatcherType(matcherType);
        SecuredObjectDAO dao = new SecuredObjectDAO(config);
        dao.setDataSource(dataSource);
        dao.setSqlRolesAndUrl(sql);
        SecuredObjectServiceImpl service = new SecuredObjectServiceImpl(config);
        service.setSecuredObjectDAO(dao);
        return service.getRolesAndUrl();
    }

    private List<ConfigAttribute> rolesFor(Map<RequestMatcher, List<ConfigAttribute>> rules, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/portal" + path);
        request.setContextPath("/portal");
        request.setServletPath(path);
        request.setQueryString("view=detail");
        return rules.entrySet().stream().filter(entry -> entry.getKey().matches(request))
                .findFirst().map(Map.Entry::getValue).orElseGet(List::of);
    }

}
