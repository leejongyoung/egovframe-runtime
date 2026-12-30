package probe.jpa;

import jakarta.persistence.EntityManagerFactory;
import org.egovframe.rte.psl.data.jpa.crud.Employee;
import org.egovframe.rte.psl.data.jpa.crud.EmployeeRepository;
import org.hibernate.Version;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.SpringVersion;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

// The same source runs in separate JVMs against the runtime parent and the Boot 4 BOM.
class MigrationIT {
    @Configuration(proxyBeanMethods = false)
    @EnableJpaRepositories(basePackageClasses = EmployeeRepository.class)
    @EnableJpaAuditing
    static class JpaConfig {
        private final Database database;
        private final String actor;
        private final boolean seed;

        JpaConfig(Database database, String actor, boolean seed) {
            this.database = database;
            this.actor = actor;
            this.seed = seed;
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory() {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(database.dataSource());
            factory.setPackagesToScan(Employee.class.getPackageName());
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setEntityManagerFactoryInterface(EntityManagerFactory.class);
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", seed ? "create-only" : "validate",
                    "hibernate.hbm2ddl.halt_on_error", "true"));
            return factory;
        }

        @Bean
        JpaTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }

        @Bean
        AuditorAware<String> auditor() {
            return () -> Optional.of(actor);
        }
    }

    private enum Phase { SEED, MIGRATE, RECOVER, RESUME, REBUILD }

    private AnnotationConfigApplicationContext open(Database database, Phase phase) {
        boolean candidate = phase == Phase.MIGRATE;
        assertEquals(candidate ? "7.4.18.Final" : "6.6.58.Final", Version.getVersionString());
        assertTrue(SpringVersion.getVersion().startsWith(candidate ? "7." : "6.2.19"));
        if (!candidate) {
            assertEquals(17, Runtime.version().feature());
        }
        System.out.printf("%s %s Spring %s Hibernate %s%n", database, phase,
                SpringVersion.getVersion(), Version.getVersionString());
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(JpaConfig.class, () -> new JpaConfig(database, phase.name(), phase == Phase.SEED));
        context.refresh();
        return context;
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void seed(Database database) {
        try (var context = open(database, Phase.SEED)) {
            var employees = context.getBean(EmployeeRepository.class);
            new TransactionTemplate(context.getBean(JpaTransactionManager.class)).executeWithoutResult(status -> {
                employees.save(new Employee("김'마루", "기획"));
                employees.save(new Employee("휴직자", null));
                employees.save(new Employee("퇴직자", "운영"));
                employees.softDeleteById(3);
                // Leave a gap at the high end: restoring MAX(id) alone would issue 4 again.
                Employee removed = employees.save(new Employee("임시", "운영"));
                assertEquals(4, removed.getId());
                employees.delete(removed);
            });
            assertOriginal(employees);
        }
    }

    private void assertOriginal(EmployeeRepository employees) {
        assertEquals(3, employees.count());
        assertEquals(List.of(1, 2), employees.findByDeletedDateIsNull().stream().map(Employee::getId).sorted().toList());
        assertEquals("김'마루", employees.findById(1).orElseThrow().getName());
        assertEquals("기획", employees.findById(1).orElseThrow().getDept());
        assertNull(employees.findById(2).orElseThrow().getDept());
        assertNotNull(employees.findById(3).orElseThrow().getDeletedDate());
        for (Employee row : employees.findAll()) {
            assertEquals("SEED", row.getCreatedBy());
            assertEquals("SEED", row.getModifiedBy());
            assertNotNull(row.getCreatedDate());
            assertNotNull(row.getModifiedDate());
        }
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void migrate(Database database) {
        try (var context = open(database, Phase.MIGRATE)) {
            var employees = context.getBean(EmployeeRepository.class);
            assertOriginal(employees);
            var tx = new TransactionTemplate(context.getBean(JpaTransactionManager.class));
            tx.executeWithoutResult(status -> {
                employees.softDeleteById(1);
                employees.flush();
                status.setRollbackOnly();
            });
            assertOriginal(employees);
            tx.executeWithoutResult(status -> {
                employees.findById(1).orElseThrow().setDept("이행");
                employees.restore(employees.findById(3).orElseThrow());
                assertEquals(5, employees.save(new Employee("전환 후 등록", "신규")).getId());
            });
            assertEquals(4, employees.findByDeletedDateIsNull().size());
            tx.executeWithoutResult(status -> {
                employees.findById(5).orElseThrow().setDept("전환 후 수정");
                employees.softDeleteById(2);
                assertEquals(6, employees.save(new Employee("마지막 '커밋'", null)).getId());
            });
            // A flushed but aborted insert advances the identity without adding a row.
            tx.executeWithoutResult(status -> {
                employees.findById(1).orElseThrow().setDept("취소");
                assertEquals(7, employees.saveAndFlush(new Employee("취소", "취소")).getId());
                status.setRollbackOnly();
            });
            assertCutover(employees);
        }
    }

    private void assertCutover(EmployeeRepository employees) {
        assertEquals(5, employees.count());
        assertEquals(List.of(1, 3, 5, 6), employees.findByDeletedDateIsNull().stream().map(Employee::getId).sorted().toList());
        Employee changed = employees.findById(1).orElseThrow();
        assertEquals("이행", changed.getDept());
        assertEquals("SEED", changed.getCreatedBy());
        assertEquals("MIGRATE", changed.getModifiedBy());
        assertNotNull(employees.findById(2).orElseThrow().getDeletedDate());
        assertNull(employees.findById(3).orElseThrow().getDeletedDate());
        Employee added = employees.findById(5).orElseThrow();
        assertEquals("전환 후 등록", added.getName());
        assertEquals("전환 후 수정", added.getDept());
        assertEquals("MIGRATE", added.getCreatedBy());
        Employee last = employees.findById(6).orElseThrow();
        assertEquals("마지막 '커밋'", last.getName());
        assertNull(last.getDept());
        assertEquals("MIGRATE", last.getCreatedBy());
        assertTrue(employees.findById(7).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void resume(Database database) {
        try (var context = open(database, Phase.RESUME)) {
            var employees = context.getBean(EmployeeRepository.class);
            assertCutover(employees);
            new TransactionTemplate(context.getBean(JpaTransactionManager.class)).executeWithoutResult(status -> {
                employees.findById(5).orElseThrow().setDept("구버전 재개");
                assertEquals(8, employees.save(new Employee("재개 후 등록", "운영")).getId());
            });
            Employee edited = employees.findById(5).orElseThrow();
            assertEquals("구버전 재개", edited.getDept());
            assertEquals("MIGRATE", edited.getCreatedBy());
            assertEquals("RESUME", edited.getModifiedBy());
            assertEquals("재개 후 등록", employees.findById(8).orElseThrow().getName());
            assertEquals(6, employees.count());
        }
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void rebuild(Database database) {
        try (var context = open(database, Phase.REBUILD)) {
            var employees = context.getBean(EmployeeRepository.class);
            assertEquals(8, employees.count());
            assertEquals("보관 후 수정", employees.findById(1).orElseThrow().getDept());
            assertNotNull(employees.findById(2).orElseThrow().getDeletedDate());
            assertNotNull(employees.findById(5).orElseThrow().getDeletedDate());
            assertEquals("마지막 '커밋'", employees.findById(6).orElseThrow().getName());
            assertTrue(employees.findById(7).isEmpty());
            Employee accepted = employees.findById(8).orElseThrow();
            assertEquals("drain", accepted.getName());
            assertEquals("NEW", accepted.getCreatedBy());
            assertEquals("연속성", accepted.getDept());
            var changes = employees.findAll().stream().filter(e -> e.getId() > accepted.getId()).toList();
            assertEquals(List.of("late-ack", "late-uncertain"),
                    changes.stream().map(Employee::getName).sorted().toList());
            changes.forEach(e -> assertEquals("NEW", e.getCreatedBy()));
            Employee added = employees.save(new Employee("재해 복구 후 등록", "운영"));
            assertTrue(changes.stream().allMatch(e -> added.getId() > e.getId()));
            Employee reread = employees.findById(added.getId()).orElseThrow();
            assertEquals("재해 복구 후 등록", reread.getName());
            assertEquals("REBUILD", reread.getCreatedBy());
            assertEquals(9, employees.count());
        }
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void recover(Database database) {
        try (var context = open(database, Phase.RECOVER)) {
            var employees = context.getBean(EmployeeRepository.class);
            assertOriginal(employees);
            assertTrue(employees.findById(5).isEmpty());
            Employee added = employees.save(new Employee("복구 후 등록", "운영"));
            assertEquals(5, added.getId());
            Employee reread = employees.findById(5).orElseThrow();
            assertEquals("복구 후 등록", reread.getName());
            assertEquals("RECOVER", reread.getCreatedBy());
            assertEquals(4, employees.count());
        }
    }
}
