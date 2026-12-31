package probe.jpa;

import com.arjuna.ats.arjuna.common.CoreEnvironmentBean;
import com.arjuna.ats.arjuna.common.ObjectStoreEnvironmentBean;
import com.arjuna.ats.arjuna.common.RecoveryEnvironmentBean;
import com.arjuna.ats.arjuna.recovery.RecoveryManager;
import com.arjuna.ats.internal.arjuna.recovery.AtomicActionRecoveryModule;
import com.arjuna.ats.internal.jta.recovery.arjunacore.JTANodeNameXAResourceOrphanFilter;
import com.arjuna.ats.internal.jta.recovery.arjunacore.JTATransactionLogXAResourceOrphanFilter;
import com.arjuna.ats.internal.jta.recovery.arjunacore.XARecoveryModule;
import com.arjuna.ats.jta.common.JTAEnvironmentBean;
import com.arjuna.ats.jta.common.jtaPropertyManager;
import com.arjuna.ats.jta.recovery.XAResourceRecoveryHelper;
import com.arjuna.common.internal.util.propertyservice.BeanPopulator;
import com.mysql.cj.jdbc.MysqlXADataSource;
import com.zaxxer.hikari.HikariDataSource;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.security.NamePrincipal;
import io.agroal.api.security.SimplePassword;
import io.agroal.narayana.NarayanaTransactionIntegration;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.apache.commons.dbcp2.BasicDataSource;
import org.egovframe.rte.psl.data.jpa.crud.Employee;
import org.egovframe.rte.psl.data.jpa.crud.EmployeeRepository;
import org.jboss.tm.XAResourceRecovery;
import org.jboss.tm.XAResourceRecoveryRegistry;
import org.mariadb.jdbc.MariaDbDataSource;
import org.postgresql.xa.PGXADataSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.jta.JtaTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import javax.sql.XAConnection;
import javax.sql.XADataSource;
import javax.transaction.xa.XAResource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.ToIntFunction;

/** Real pools and a real coordinator around the fork's repository. The runner owns every database and kill. */
public final class PooledJta {
    private static final int POOL = 3;
    private static final int THREADS = 8;
    private static final int TRANSFERS = 24;
    private static final String NODE = "jakarta5";

    private static volatile String hold;
    private static Path marker;

    static final class Refused extends RuntimeException {
    }

    @EnableJpaAuditing
    @EnableTransactionManagement
    static class Config {
    }

    static class Staff {
        private final Map<Database, EmployeeRepository> repositories = new EnumMap<>(Database.class);
        private final Map<Database, EntityManager> managers = new EnumMap<>(Database.class);
        private final Map<Database, Set<String>> sessions = new EnumMap<>(Database.class);

        Staff(Map<Database, EntityManagerFactory> factories) {
            factories.forEach((database, factory) -> {
                EntityManager manager = SharedEntityManagerCreator.createSharedEntityManager(factory);
                managers.put(database, manager);
                repositories.put(database, new JpaRepositoryFactory(manager).getRepository(EmployeeRepository.class));
                sessions.put(database, ConcurrentHashMap.newKeySet());
            });
        }

        /** Inserts and edits through every repository before the outcome is decided. */
        @Transactional
        public void hire(String name, boolean refuse) {
            repositories.forEach((database, employees) -> {
                employees.saveAndFlush(new Employee(name, "풀"));
                employees.findById(3).orElseThrow().setDept(name);
                employees.flush();
                sessions.get(database).add(managers.get(database).createNativeQuery(
                        database == Database.POSTGRESQL ? "SELECT pg_backend_pid()" : "SELECT connection_id()")
                        .getSingleResult().toString());
            });
            if (refuse) {
                throw new Refused();
            }
        }

        public int sessionCount(Database database) {
            return sessions.get(database).size();
        }

        @Transactional(readOnly = true)
        public Map<Database, List<String>> names() {
            var result = new EnumMap<Database, List<String>>(Database.class);
            repositories.forEach((database, employees) -> result.put(database, employees.findAll().stream()
                    .filter(row -> "풀".equals(row.getDept())).map(Employee::getName).sorted().toList()));
            return result;
        }
    }

    /** Stops the coordinator at an exact two-phase boundary until the runner sends SIGKILL. */
    public static final class HoldingPostgres extends PGXADataSource {
        @Override
        public XAConnection getXAConnection(String user, String password) throws SQLException {
            XAConnection connection = super.getXAConnection(user, password);
            XAResource actual = connection.getXAResource();
            XAResource guarded = proxy(XAResource.class, actual, null);
            return proxy(XAConnection.class, connection, guarded);
        }

        private static <T> T proxy(Class<T> type, Object target, XAResource resource) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
                if (resource != null && method.getName().equals("getXAResource")) {
                    return resource;
                }
                if (method.getName().equals("commit")) {
                    pause("commit");
                }
                try {
                    Object result = method.invoke(target, args);
                    if (method.getName().equals("prepare")) {
                        pause("prepare");
                    }
                    return result;
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
            }));
        }

        private static void pause(String phase) throws Exception {
            if (phase.equals(hold)) {
                Files.writeString(marker, phase);
                Thread.sleep(Duration.ofMinutes(5).toMillis());
                throw new IllegalStateException("The runner did not kill the coordinator");
            }
        }
    }

    private static String url(Database database) {
        return "jdbc:" + database.name().toLowerCase() + "://127.0.0.1:"
                + Integer.parseInt(System.getenv("JAKARTA_" + database + "_PORT")) + "/jakarta_probe";
    }

    private static String password(Database database) {
        return System.getenv("JAKARTA_" + database + "_PASSWORD");
    }

    private static AnnotationConfigApplicationContext open(Map<Database, ? extends DataSource> sources, boolean jta) {
        var context = new AnnotationConfigApplicationContext();
        context.register(Config.class);
        context.registerBean(AuditorAware.class, () -> () -> Optional.of("POOL"));
        sources.forEach((database, source) -> context.registerBean(database.name(),
                LocalContainerEntityManagerFactoryBean.class, () -> unit(database, source, jta)));
        context.registerBean("transactionManager", PlatformTransactionManager.class, () -> jta
                ? new JtaTransactionManager(com.arjuna.ats.jta.UserTransaction.userTransaction(),
                        com.arjuna.ats.jta.TransactionManager.transactionManager())
                : new JpaTransactionManager(factories(context, sources.keySet()).values().iterator().next()));
        context.registerBean(Staff.class, () -> new Staff(factories(context, sources.keySet())));
        context.refresh();
        return context;
    }

    private static Map<Database, EntityManagerFactory> factories(GenericApplicationContext context, Set<Database> keys) {
        var result = new EnumMap<Database, EntityManagerFactory>(Database.class);
        keys.forEach(database -> result.put(database, context.getBean(database.name(), EntityManagerFactory.class)));
        return result;
    }

    private static LocalContainerEntityManagerFactoryBean unit(Database database, DataSource source, boolean jta) {
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setPersistenceUnitName(database.name());
        factory.setPackagesToScan(Employee.class.getPackageName());
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setEntityManagerFactoryInterface(EntityManagerFactory.class);
        factory.getJpaPropertyMap().put("hibernate.hbm2ddl.auto", "validate");
        if (jta) {
            factory.setJtaDataSource(source);
            factory.getJpaPropertyMap().put("hibernate.transaction.jta.platform",
                    "org.hibernate.engine.transaction.jta.platform.internal.JBossStandAloneJtaPlatform");
        } else {
            factory.setDataSource(source);
        }
        return factory;
    }

    /** More callers than connections. Every third transfer fails after all of its rows were flushed. */
    private static List<String> contend(Staff staff, String prefix) throws Exception {
        var committed = new ArrayList<String>();
        var executor = Executors.newFixedThreadPool(THREADS);
        try {
            var tasks = new ArrayList<Future<String>>();
            for (int i = 0; i < TRANSFERS; i++) {
                String name = prefix + "-" + i;
                boolean refuse = i % 3 == 2;
                tasks.add(executor.submit(() -> {
                    try {
                        staff.hire(name, refuse);
                    } catch (Refused expected) {
                        return null;
                    }
                    return name;
                }));
            }
            for (var task : tasks) {
                String name = task.get();
                if (name != null) {
                    committed.add(name);
                }
            }
        } finally {
            executor.shutdownNow();
        }
        return new ArrayList<>(new TreeSet<>(committed));
    }

    private static BasicDataSource dbcp(Database database) {
        var pool = new BasicDataSource();
        pool.setUrl(url(database));
        pool.setUsername("probe");
        pool.setPassword(password(database));
        pool.setMaxTotal(POOL);
        pool.setMaxWait(Duration.ofSeconds(30));
        return pool;
    }

    private static HikariDataSource hikari(Database database) {
        var pool = new HikariDataSource();
        pool.setJdbcUrl(url(database));
        pool.setUsername("probe");
        pool.setPassword(password(database));
        pool.setMaximumPoolSize(POOL);
        pool.setConnectionTimeout(30_000);
        return pool;
    }

    private static <T extends DataSource & AutoCloseable> Map<String, Object> local(
            Database database, T source, String prefix, ToIntFunction<T> active) throws Exception {
        try (T pool = source; var context = open(Map.of(database, pool), false)) {
            var staff = context.getBean(Staff.class);
            var committed = contend(staff, prefix);
            return Map.of("committed", committed, "read", staff.names().get(database),
                    "active", active.applyAsInt(pool), "sessions", staff.sessionCount(database));
        }
    }

    private static Map<String, Object> local(String mode) throws Exception {
        var report = new java.util.LinkedHashMap<String, Object>();
        for (Database database : Database.values()) {
            report.put(database.name(), mode.equals("hikari")
                    ? local(database, hikari(database), mode, pool -> pool.getHikariPoolMXBean().getActiveConnections())
                    : local(database, dbcp(database), mode, BasicDataSource::getNumActive));
        }
        return report;
    }

    private static void configure(Path store) {
        try {
            BeanPopulator.getDefaultInstance(CoreEnvironmentBean.class).setNodeIdentifier(NODE);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        BeanPopulator.getDefaultInstance(ObjectStoreEnvironmentBean.class).setObjectStoreDir(store.toString());
        for (String name : List.of("communicationStore", "stateStore")) {
            BeanPopulator.getNamedInstance(ObjectStoreEnvironmentBean.class, name).setObjectStoreDir(store.toString());
        }
        var recovery = BeanPopulator.getDefaultInstance(RecoveryEnvironmentBean.class);
        recovery.setRecoveryModuleClassNames(List.of(
                AtomicActionRecoveryModule.class.getName(), XARecoveryModule.class.getName()));
        recovery.setExpiryScannerClassNames(List.of());
        recovery.setRecoveryBackoffPeriod(1);
        JTAEnvironmentBean jta = jtaPropertyManager.getJTAEnvironmentBean();
        jta.setXaRecoveryNodes(List.of(NODE));
        jta.setXaResourceOrphanFilterClassNames(List.of(JTATransactionLogXAResourceOrphanFilter.class.getName(),
                JTANodeNameXAResourceOrphanFilter.class.getName()));
        // Only this JVM can own transactions of this node, so the drill need not wait the default 20 seconds.
        jta.setOrphanSafetyInterval(1000);
    }

    /** Agroal hands over the pool's own recovery connection; Narayana asks for it on every scan. */
    private static final class Registry implements XAResourceRecoveryRegistry {
        private final Map<XAResourceRecovery, XAResourceRecoveryHelper> helpers = new ConcurrentHashMap<>();

        @Override
        public void addXAResourceRecovery(XAResourceRecovery source) {
            var helper = new XAResourceRecoveryHelper() {
                @Override
                public boolean initialise(String unused) {
                    return true;
                }

                @Override
                public XAResource[] getXAResources() {
                    return source.getXAResources();
                }
            };
            helpers.put(source, helper);
            XARecoveryModule.getRegisteredXARecoveryModule().addXAResourceRecoveryHelper(helper);
        }

        @Override
        public void removeXAResourceRecovery(XAResourceRecovery source) {
            XARecoveryModule.getRegisteredXARecoveryModule().removeXAResourceRecoveryHelper(helpers.remove(source));
        }
    }

    private static AgroalDataSource pool(Database database, Registry registry) throws SQLException {
        Class<? extends XADataSource> driver = switch (database) {
            case POSTGRESQL -> HoldingPostgres.class;
            case MYSQL -> MysqlXADataSource.class;
            case MARIADB -> MariaDbDataSource.class;
        };
        var user = new NamePrincipal("probe");
        var credential = new SimplePassword(password(database));
        var integration = new NarayanaTransactionIntegration(com.arjuna.ats.jta.TransactionManager.transactionManager(),
                jtaPropertyManager.getJTAEnvironmentBean().getTransactionSynchronizationRegistry(),
                database.name(), false, registry);
        return AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().metricsEnabled()
                .connectionPoolConfiguration(pool -> pool.maxSize(POOL).acquisitionTimeout(Duration.ofSeconds(30))
                        .transactionIntegration(integration)
                        .connectionFactoryConfiguration(factory -> factory.connectionProviderClass(driver)
                                .jdbcUrl(url(database)).principal(user).credential(credential)
                                .recoveryPrincipal(user).recoveryCredential(credential))));
    }

    private static Map<String, Object> coordinated(String mode, Path store) throws Exception {
        configure(store);
        RecoveryManager manager = RecoveryManager.manager(RecoveryManager.DIRECT_MANAGEMENT);
        manager.initialize();
        var registry = new Registry();
        var pools = new EnumMap<Database, AgroalDataSource>(Database.class);
        var report = new java.util.LinkedHashMap<String, Object>();
        try {
            for (Database database : Database.values()) {
                pools.put(database, pool(database, registry));
            }
            if (mode.equals("recover")) {
                // Two scans: the first can only observe a participant, a later one may settle it.
                for (int i = 0; i < 3; i++) {
                    manager.scan();
                    Thread.sleep(1200);
                }
            }
            try (var context = open(pools, true)) {
                var staff = context.getBean(Staff.class);
                if (mode.equals("run")) {
                    report.put("committed", contend(staff, "jta"));
                } else if (!mode.equals("recover")) {
                    hold = mode;
                    staff.hire("crash-" + mode, false);
                    throw new IllegalStateException("Reached the end of a held transaction");
                }
                staff.names().forEach((database, names) -> report.put(database.name(), Map.of("read", names,
                        "active", pools.get(database).getMetrics().activeCount(),
                        "created", pools.get(database).getMetrics().creationCount(),
                        "peak", pools.get(database).getMetrics().maxUsedCount(),
                        "sessions", staff.sessionCount(database))));
            }
        } finally {
            pools.values().forEach(AgroalDataSource::close);
            manager.terminate();
        }
        return report;
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path output = Path.of(args[1]);
        marker = output;
        var report = Set.of("local", "hikari").contains(mode) ? local(mode) : coordinated(mode, Path.of(args[2]));
        Files.writeString(output, JsonMapper.shared().writeValueAsString(report));
        System.exit(0);
    }
}
