package org.egovframe.rte.fdl.security.bean;

import org.egovframe.rte.fdl.security.config.EgovSecurityConfig;
import org.egovframe.rte.fdl.security.secureobject.impl.SecuredObjectDAO;
import org.egovframe.rte.fdl.security.secureobject.impl.SecuredObjectServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.ConfigAttribute;
import org.springframework.security.access.SecurityConfig;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 트랜잭션과 동시 재적재에서 마지막으로 확정된 정책만 적용하는지 확인합니다.
 * security.jdbc.url·username·password를 지정하면 메모리 DB 대신 해당 DB에서 실행합니다.
 */
class ReloadTransactionTest {

    private static final String URL = System.getProperty("security.jdbc.url", "jdbc:hsqldb:mem:reload;hsqldb.tx=mvcc");
    private static final String USERNAME = System.getProperty("security.jdbc.username", "sa");
    private static final String PASSWORD = System.getProperty("security.jdbc.password", "");

    private final DataSource database = new DriverManagerDataSource(URL, USERNAME, PASSWORD);
    private final JdbcTemplate jdbc = new JdbcTemplate(database);
    private TransactionTemplate transaction;
    private EgovReloadableFilterInvocationSecurityMetadataSource source;

    @BeforeEach
    void loadPolicy() {
        jdbc.execute("DROP TABLE IF EXISTS url_policy");
        jdbc.execute("CREATE TABLE url_policy (url VARCHAR(50) PRIMARY KEY, authority VARCHAR(50))");
        jdbc.update("INSERT INTO url_policy VALUES ('^/admin$', 'ROLE_ADMIN')");
        jdbc.update("INSERT INTO url_policy VALUES ('^/report$', 'ROLE_REPORTER')");
        connect(database);
        source.reload();
        assertPolicy("ROLE_ADMIN", "ROLE_REPORTER");
    }

    @AfterEach
    void dropPolicy() {
        jdbc.execute("DROP TABLE url_policy");
    }

    @Test
    void rolledBackPolicyIsNeverApplied() {
        transaction.executeWithoutResult(status -> {
            changePolicy(jdbc, "/admin", "ROLE_USER");
            source.reload();
            status.setRollbackOnly();
        });

        assertPolicy("ROLE_ADMIN", "ROLE_REPORTER");
        source.reload();
        assertPolicy("ROLE_ADMIN", "ROLE_REPORTER");
    }

    @Test
    void finalPolicyIsAppliedOnlyAfterCommit() {
        transaction.executeWithoutResult(status -> {
            changePolicy(jdbc, "/admin", "ROLE_USER");
            source.reload();
            assertPolicy("ROLE_ADMIN", "ROLE_REPORTER");
            changePolicy(jdbc, "/admin", "ROLE_MANAGER");
        });

        assertPolicy("ROLE_MANAGER", "ROLE_REPORTER");
    }

    @Test
    void policyIsAppliedImmediatelyWithoutTransaction() {
        changePolicy(jdbc, "/admin", "ROLE_USER");
        source.reload();

        assertPolicy("ROLE_USER", "ROLE_REPORTER");
    }

    /** 트랜잭션이 이전 스냅샷을 읽었어도 커밋 후에는 다른 연결에서 확정한 권한까지 조회해야 합니다. */
    @Test
    void policyCommittedByAnotherConnectionIsVisibleAfterRepeatableRead() {
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.executeWithoutResult(status -> {
            assertEquals(2, jdbc.queryForList("SELECT authority FROM url_policy").size());
            CompletableFuture.runAsync(() -> changePolicy(jdbc, "/report", "ROLE_AUDITOR")).orTimeout(10, TimeUnit.SECONDS).join();
            assertEquals("ROLE_REPORTER", jdbc.queryForObject(
                    "SELECT authority FROM url_policy WHERE url = '^/report$'", String.class));
            changePolicy(jdbc, "/admin", "ROLE_USER");
            source.reload();
        });

        assertPolicy("ROLE_USER", "ROLE_AUDITOR");
    }

    /** 먼저 커밋한 쪽이 이전 정책을 읽고 멈춘 사이 다음 변경이 커밋되고 반영되는 순서를 만듭니다. */
    @Test
    void olderReloadDoesNotReplaceNewerPolicy() throws Exception {
        CountDownLatch oldPolicyRead = new CountDownLatch(1);
        CountDownLatch newPolicyApplied = new CountDownLatch(1);
        Thread first = new Thread(() -> transaction.executeWithoutResult(status -> {
            changePolicy(jdbc, "/admin", "ROLE_USER");
            source.reload();
        }));
        source.setSecuredObjectService(new SecuredObjectServiceImpl(new EgovSecurityConfig()) {
            {
                setSecuredObjectDAO(dao(database));
            }

            @Override
            public LinkedHashMap<RequestMatcher, List<ConfigAttribute>> getRolesAndUrl() {
                LinkedHashMap<RequestMatcher, List<ConfigAttribute>> roles = super.getRolesAndUrl();
                if (Thread.currentThread() == first) {
                    oldPolicyRead.countDown();
                    try {
                        newPolicyApplied.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return roles;
            }
        });

        first.start();
        assertTrue(oldPolicyRead.await(10, TimeUnit.SECONDS));
        transaction.executeWithoutResult(status -> {
            changePolicy(jdbc, "/admin", "ROLE_MANAGER");
            source.reload();
        });
        assertPolicy("ROLE_MANAGER", "ROLE_REPORTER");
        newPolicyApplied.countDown();
        first.join(10_000);

        assertEquals(Thread.State.TERMINATED, first.getState());
        assertPolicy("ROLE_MANAGER", "ROLE_REPORTER");
    }

    private void connect(DataSource dataSource) {
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        SecuredObjectServiceImpl service = new SecuredObjectServiceImpl(new EgovSecurityConfig());
        service.setSecuredObjectDAO(dao(dataSource));
        source = new EgovReloadableFilterInvocationSecurityMetadataSource(new LinkedHashMap<>());
        source.setSecuredObjectService(service);
    }

    private static SecuredObjectDAO dao(DataSource dataSource) {
        SecuredObjectDAO dao = new SecuredObjectDAO(new EgovSecurityConfig());
        dao.setDataSource(dataSource);
        dao.setSqlRolesAndUrl("SELECT url, authority FROM url_policy ORDER BY url");
        return dao;
    }

    private static void changePolicy(JdbcTemplate jdbc, String url, String authority) {
        assertEquals(1, jdbc.update("UPDATE url_policy SET authority = ? WHERE url = ?", authority, "^" + url + "$"));
    }

    private void assertPolicy(String... authorities) {
        Set<ConfigAttribute> expected = Stream.of(authorities).map(SecurityConfig::new).collect(Collectors.toSet());
        assertEquals(expected, source.getAllConfigAttributes());
    }
}
