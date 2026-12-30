package probe.jpa;

import jakarta.persistence.CheckConstraint;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Table;
import org.egovframe.rte.psl.data.jpa.entity.EgovSoftDeletableEntity;
import org.egovframe.rte.psl.data.jpa.repository.EgovCrudRepository;
import org.hibernate.SessionFactory;
import org.hibernate.Version;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringJUnitConfig(DatabaseJpaTest.JpaConfig.class)
@DirtiesContext
abstract class DatabaseJpaTest {

    enum Database {
        POSTGRESQL("PostgreSQL", "17.6"),
        MYSQL("MySQL", "8.0.46"),
        MARIADB("MariaDB", "11.4.14");

        final String product;
        final String version;

        Database(String product, String version) {
            this.product = product;
            this.version = version;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableJpaRepositories(basePackageClasses = ArticleRepository.class, considerNestedRepositories = true)
    @EnableJpaAuditing
    static class JpaConfig {

        @Bean
        DataSource dataSource(@Value("${probe.database}") Database database) {
            String prefix = "JAKARTA_" + database.name();
            int port = Integer.parseInt(System.getenv(prefix + "_PORT"));
            String password = Objects.requireNonNull(System.getenv(prefix + "_PASSWORD"), prefix + "_PASSWORD");
            String url = "jdbc:" + database.name().toLowerCase(Locale.ROOT) + "://127.0.0.1:" + port + "/jakarta_probe";
            return new DriverManagerDataSource(url, "probe", password);
        }

        @Bean
        TransactionTemplate transactions(JpaTransactionManager manager) {
            return new TransactionTemplate(manager);
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setPackagesToScan(Article.class.getPackageName());
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop",
                    "hibernate.hbm2ddl.halt_on_error", "true"));
            return factory;
        }

        @Bean
        JpaTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }

        @Bean
        AuditorAware<String> auditor() {
            return () -> Optional.of("담당자");
        }
    }

    @Entity(name = "Article")
    @Table(name = "ee11_article", check = @CheckConstraint(name = "priority_nonnegative", constraint = "priority >= 0"))
    public static class Article extends EgovSoftDeletableEntity {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        private Long id;

        @Column(nullable = false, unique = true, length = 40)
        private String title;

        @Column(nullable = false, length = 20)
        private String category;

        @Column(nullable = false)
        private int priority;

        protected Article() {
        }

        Article(String title, String category, int priority) {
            this.title = title;
            this.category = category;
            this.priority = priority;
        }
    }

    interface ArticleRepository extends EgovCrudRepository<Article, Long> {
    }

    @Autowired
    private ArticleRepository articles;

    @Autowired
    private TransactionTemplate transactions;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${probe.database}")
    private Database database;

    @Test
    void usesJpa32WithHibernate7OnRequestedDatabase(@Autowired DataSource dataSource) throws SQLException {
        assertEquals("3.2", EntityManager.class.getPackage().getSpecificationVersion());
        assertNotNull(entityManager.getEntityManagerFactory().unwrap(SessionFactory.class));
        assertTrue(Version.getVersionString().startsWith("7."), Version.getVersionString());
        try (var connection = dataSource.getConnection()) {
            var metadata = connection.getMetaData();
            assertEquals(database.product, metadata.getDatabaseProductName());
            assertTrue(metadata.getDatabaseProductVersion().startsWith(database.version), metadata.getDatabaseProductVersion());
        }
    }

    @Test
    void enforcesGeneratedColumnAndTableConstraints(@Autowired DataSource dataSource) throws SQLException {
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            String schema = database == Database.POSTGRESQL ? "current_schema()" : "database()";
            try (var columns = sql.executeQuery("""
                    select character_maximum_length from information_schema.columns
                    where table_schema = %s and table_name = 'ee11_article' and column_name = 'created_by'
                    """.formatted(schema))) {
                assertTrue(columns.next());
                assertEquals(100, columns.getInt(1));
            }
            String insert = "insert into ee11_article (title, category, priority) values ";
            assertConstraint(assertThrows(SQLException.class,
                    () -> sql.executeUpdate(insert + "(null, 'DDL', 0)")), "23502", 1048);
            assertConstraint(assertThrows(SQLException.class,
                    () -> sql.executeUpdate(insert + "('중복', 'DDL', 0), ('중복', 'DDL', 1)")), "23505", 1062);
            assertConstraint(assertThrows(SQLException.class,
                    () -> sql.executeUpdate(insert + "('음수', 'DDL', -1)")), "23514",
                    database == Database.MYSQL ? 3819 : 4025);
        }
    }

    private void assertConstraint(SQLException failure, String postgresState, int vendorCode) {
        // MySQL과 MariaDB는 NOT NULL과 UNIQUE에 같은 SQLSTATE(23000)를 사용합니다.
        if (database == Database.POSTGRESQL) {
            assertEquals(postgresState, failure.getSQLState(), failure::getMessage);
        } else {
            assertEquals(vendorCode, failure.getErrorCode(), failure::getMessage);
        }
    }

    @Test
    void pagesCommittedActiveArticlesByPriorityAndId() {
        String category = "오늘의 '공지'";
        transactions.executeWithoutResult(status -> {
            articles.save(new Article("일반", category, 0));
            articles.save(new Article("긴급 1", category, 2));
            articles.save(new Article("긴급 2", category, 2));
            articles.save(new Article("다른 분류", "안내", 3));
            Article hidden = articles.save(new Article("삭제", category, 3));
            articles.softDeleteById(hidden.id);
        });

        transactions.executeWithoutResult(status -> {
            assertEquals(List.of("긴급 1", "긴급 2"), titles(category, 0));
            assertEquals(List.of("일반"), titles(category, 2));
            assertTrue(titles(category, 4).isEmpty());
            assertTrue(titles("공지", 0).isEmpty());
        });
    }

    private List<String> titles(String category, int offset) {
        return entityManager.createQuery("""
                select a.title from Article a where a.category = :category and a.deletedDate is null
                order by a.priority desc, a.id asc
                """, String.class)
                .setParameter("category", category)
                .setFirstResult(offset)
                .setMaxResults(2)
                .getResultList();
    }

    @Test
    void rollingBackFlushedChangesPreservesCommittedArticleAndAuditFields() {
        Long id = transactions.execute(status -> articles.save(new Article("원본", "보관", 0)).id);
        transactions.executeWithoutResult(status -> {
            articles.softDeleteById(id);
            articles.save(new Article("임시", "보관", 1));
            articles.flush();
            entityManager.clear();
            assertNotNull(articles.findById(id).orElseThrow().getDeletedDate());
            assertEquals(List.of("임시"), titles("보관", 0));
            status.setRollbackOnly();
        });

        transactions.executeWithoutResult(status -> {
            Article original = articles.findById(id).orElseThrow();
            assertNull(original.getDeletedDate());
            assertEquals("담당자", original.getCreatedBy());
            assertEquals("담당자", original.getModifiedBy());
            assertNotNull(original.getCreatedDate());
            assertNotNull(original.getModifiedDate());
            assertEquals(List.of("원본"), titles("보관", 0));
            assertNull(entityManager.createQuery("select a from Article a where a.title = :title", Article.class)
                    .setParameter("title", "임시").getSingleResultOrNull());
        });
    }
}
