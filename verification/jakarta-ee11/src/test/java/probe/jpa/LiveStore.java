package probe.jpa;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.egovframe.rte.psl.data.jpa.crud.Employee;
import org.egovframe.rte.psl.data.jpa.crud.EmployeeRepository;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.hibernate.Session;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Loopback-only test process. The runner starts it with each tested Spring classpath. */
public final class LiveStore {
    private final Map<Database, Store> stores = new EnumMap<>(Database.class);
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final CountDownLatch drain = new CountDownLatch(1);
    private final CountDownLatch crash = new CountDownLatch(1);
    private final Map<String, CountDownLatch> publishing = new ConcurrentHashMap<>();
    private final boolean ship = Boolean.parseBoolean(System.getenv("JAKARTA_SHIP_EVENTS"));
    private final String recorder = System.getenv("JAKARTA_RECORDER_PORT");
    private final boolean quorum = Boolean.parseBoolean(System.getenv("JAKARTA_QUORUM"));
    private final boolean checkHolds = recorder != null || Boolean.parseBoolean(System.getenv("JAKARTA_CHECK_HOLDS"));

    private static final class Unconfirmed extends RuntimeException {
        Unconfirmed(String phase, IOException cause) {
            super(phase, cause);
        }
    }

    private void record(String phase, String path, String data) {
        try {
            var uri = URI.create("http://127.0.0.1:" + Integer.parseInt(recorder) + "/" + phase + path);
            var connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(90000);
            connection.setInstanceFollowRedirects(false);
            connection.setDoOutput(true);
            byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try {
                try (var output = connection.getOutputStream()) {
                    output.write(bytes);
                }
                if (connection.getResponseCode() != 204) {
                    throw new IOException("No durable receipt");
                }
            } finally {
                connection.disconnect();
            }
        } catch (IOException error) {
            // A failed receipt must not tell a retrying client whether the DB committed.
            throw new Unconfirmed("unconfirmed", error);
        }
    }

    private void protect(Store store, Database db, String path, String key, Employee employee) {
        int id = employee.getId();
        // Capture the flushed revision, not the possibly newer row seen during recovery.
        String quote = db == Database.POSTGRESQL ? "quote_nullable" : "QUOTE";
        String columns = "id,name,dept,created_by,created_date,modified_by,modified_date,deleted_date";
        String values = quote + "(" + columns.replace(",", ")," + quote + "(") + ")";
        String image = store.manager.createNativeQuery("SELECT concat_ws(','," + values
                + ") FROM crud_employee WHERE id = ?1").setParameter(1, id).getSingleResult().toString();
        Number previous = (Number) store.manager.createNativeQuery(
                "SELECT COALESCE(MAX(revision),0) FROM probe_commit WHERE employee_id=?1")
                .setParameter(1, id).getSingleResult();
        store.manager.createNativeQuery("INSERT INTO probe_commit (op_key,employee_id,revision,row_image) "
                + "VALUES (?1,?2,?3,?4)").setParameter(1, key).setParameter(2, id)
                .setParameter(3, previous.intValue() + 1).setParameter(4, image).executeUpdate();
        if (quorum) {
            String payload = id + ":" + (previous.intValue() + 1) + ":" + image;
            store.manager.unwrap(Session.class).doWork(connection ->
                    PreparedDataSource.participant(connection).onPrepared(() -> record("prepare", path, payload)));
        } else {
            record("prepare", path, image);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // No HTTP success for a committed row until its decision is durable too.
                record("commit", path, Integer.toString(id));
            }
        });
    }

    @EnableTransactionManagement
    static class TransactionConfig {
    }

    class Store {
        private final EmployeeRepository employees;
        private final EntityManager manager;

        Store(EmployeeRepository employees, EntityManager manager) {
            this.employees = employees;
            this.manager = manager;
        }

        @Transactional
        public Registration register(Database database, String[] parts, String path, String gate, boolean read) {
            String key = parts[2];
            boolean edit = recorder != null && parts.length == 5;
            if (quorum && !read) {
                manager.unwrap(Session.class).doWork(connection -> PreparedDataSource.participant(connection).begin(key));
            }
            Employee existing = lookup(edit ? parts[3] : key);
            if (read) {
                return new Registration(existing, false);
            }
            if (checkHolds && !manager.createNativeQuery("SELECT op_key FROM probe_hold WHERE op_key=?1")
                    .setParameter(1, key).getResultList().isEmpty()) {
                throw new Unconfirmed("held", null);
            }
            if (recorder != null) {
                var proofs = manager.createNativeQuery("SELECT employee_id,confirmed FROM probe_commit "
                        + "WHERE op_key=?1").setParameter(1, key).getResultList();
                if (!proofs.isEmpty()) {
                    Object[] proof = (Object[]) proofs.get(0);
                    if (existing != null && ((Number) proof[0]).intValue() == existing.getId()
                            && ((Number) proof[1]).intValue() == 1) {
                        return new Registration(existing, true);
                    }
                    throw new Unconfirmed("existing", null);
                }
                if (edit != (existing != null)) {
                    throw new Unconfirmed("target", null);
                }
            } else if (existing != null) {
                return new Registration(existing, false);
            }
            if ("durable".equals(gate)) {
                employees.findById(1).orElseThrow().setDept("보관 후 수정");
                employees.softDeleteById(5);
            }
            if (edit) {
                existing.setDept(parts[4]);
            }
            Employee saved = employees.saveAndFlush(edit ? existing : new Employee(key, "연속성"));
            if (recorder != null) {
                protect(this, database, path, key, saved);
            }
            if (quorum && "rollback".equals(gate)) {
                throw new Unconfirmed("rollback", null);
            }
            if (ship) {
                manager.createNativeQuery("insert into probe_outbox select * from crud_employee where id = ?1")
                        .setParameter(1, saved.getId()).executeUpdate();
            }
            if ("drain".equals(gate)) {
                hold(path, drain);
            } else if ("before".equals(gate)) {
                hold(path, crash);
            }
            return new Registration(saved, false);
        }
        Employee lookup(String key) {
            var rows = manager.createQuery("select e from Employee e where e.name = :key", Employee.class)
                    .setParameter("key", key).getResultList();
            if (rows.size() > 1) {
                throw new IllegalStateException("Duplicate operation: " + key);
            }
            return rows.isEmpty() ? null : rows.get(0);
        }
    }

    private LiveStore(String actor) {
        for (Database db : Database.values()) {
            var context = new AnnotationConfigApplicationContext();
            context.registerBean(MigrationIT.JpaConfig.class, () -> new MigrationIT.JpaConfig(db, actor, false));
            context.register(TransactionConfig.class);
            context.registerBean(Store.class, () -> new Store(context.getBean(EmployeeRepository.class),
                    SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class))));
            context.refresh();
            context.registerShutdownHook();
            context.getBean(EmployeeRepository.class).count();
            stores.put(db, context.getBean(Store.class));
        }
    }

    private void hold(String path, CountDownLatch gate) {
        pending.add(path);
        try {
            if (!gate.await(120, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Fault injection timed out: " + path);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        } finally {
            pending.remove(path);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/pending")) {
                reply(exchange, 200, String.join("\n", pending));
                return;
            }
            if (path.equals("/published")) {
                publishing.values().forEach(CountDownLatch::countDown);
                reply(exchange, 200, "confirmed");
                return;
            }
            if (path.equals("/release")) {
                drain.countDown();
                reply(exchange, 200, "released");
                return;
            }
            String[] parts = path.split("/");
            execute(exchange, Database.valueOf(parts[1]), parts, path);
        }
    }

    private record Registration(Employee row, boolean repeated) {
    }

    private void execute(HttpExchange exchange, Database database, String[] parts, String path) throws IOException {
        String gate = exchange.getRequestURI().getQuery();
        try {
            Registration result = stores.get(database).register(database, parts, path, gate,
                    exchange.getRequestMethod().equals("GET"));
            Employee row = result.row();
            if ("publish".equals(gate)) {
                CountDownLatch receipt = new CountDownLatch(1);
                publishing.put(path, receipt);
                try {
                    hold(path, receipt);
                } finally {
                    publishing.remove(path);
                }
            } else if ("after".equals(gate)) {
                hold(path, crash);
            } else if ("durable".equals(gate)) {
                // Leave the commit visible while the test controls delivery of the response.
                hold(path, drain);
            }
            if (row == null) {
                reply(exchange, 404, "missing");
            } else {
                reply(exchange, result.repeated() ? 409 : 200,
                        row.getId() + ":" + row.getName() + ":" + row.getCreatedBy());
            }
        } catch (Unconfirmed failure) {
            reply(exchange, 503, failure.getMessage());
        }
    }

    private static void reply(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    public static void main(String[] args) throws IOException {
        var store = new LiveStore(args[0]);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(12));
        server.createContext("/", store::handle);
        server.start();
        Files.writeString(Path.of(args[1]), Integer.toString(server.getAddress().getPort()));
    }
}
