package probe.jpa;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.egovframe.rte.psl.data.jpa.crud.Employee;
import org.egovframe.rte.psl.data.jpa.crud.EmployeeRepository;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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
            throw new Unconfirmed(phase, error);
        }
    }

    private void protect(Store store, Database db, String path, Employee employee) {
        int id = employee.getId();
        // Rollback removes both the business row and the unique operation witness.
        store.manager.createNativeQuery("INSERT INTO probe_commit (op_key, employee_id) VALUES (?1, ?2)")
                .setParameter(1, employee.getName()).setParameter(2, id).executeUpdate();
        // Use the inserting transaction's view, including DB-rounded audit timestamps.
        String quote = db == Database.POSTGRESQL ? "quote_nullable" : "QUOTE";
        String columns = "id,name,dept,created_by,created_date,modified_by,modified_date,deleted_date";
        String values = quote + "(" + columns.replace(",", ")," + quote + "(") + ")";
        String image = store.manager.createNativeQuery("SELECT concat_ws(','," + values
                + ") FROM crud_employee WHERE id = ?1").setParameter(1, id).getSingleResult().toString();
        record("prepare", path, image);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // No HTTP success for a committed row until its decision is durable too.
                record("commit", path, Integer.toString(id));
            }
        });
    }

    private record Store(EmployeeRepository employees, EntityManager manager, TransactionTemplate transactions) {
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
            context.refresh();
            context.registerShutdownHook();
            var employees = context.getBean(EmployeeRepository.class);
            employees.count();
            stores.put(db, new Store(employees,
                    SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class)),
                    new TransactionTemplate(context.getBean(JpaTransactionManager.class))));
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
            execute(exchange, Database.valueOf(parts[1]), parts[2], path);
        }
    }

    private record Registration(Employee row, boolean repeated) {
    }

    private void execute(HttpExchange exchange, Database database, String key, String path) throws IOException {
        Store store = stores.get(database);
        String gate = exchange.getRequestURI().getQuery();
        try {
            Registration result = store.transactions.execute(status -> {
                Employee existing = store.lookup(key);
                if (recorder != null && existing != null && exchange.getRequestMethod().equals("POST")) {
                    var proof = store.manager.createNativeQuery("SELECT employee_id FROM probe_commit "
                            + "WHERE op_key = ?1 AND employee_id = ?2 AND confirmed = 1")
                            .setParameter(1, key).setParameter(2, existing.getId()).getResultList();
                    if (proof.isEmpty()) {
                        throw new Unconfirmed("existing", null);
                    }
                    return new Registration(existing, true);
                }
                if (existing != null || exchange.getRequestMethod().equals("GET")) {
                    return new Registration(existing, false);
                }
                if ("durable".equals(gate)) {
                    store.employees.findById(1).orElseThrow().setDept("보관 후 수정");
                    store.employees.softDeleteById(5);
                }
                Employee saved = store.employees.saveAndFlush(new Employee(key, "연속성"));
                if (recorder != null) {
                    protect(store, database, path, saved);
                }
                if (ship) {
                    store.manager.createNativeQuery("insert into probe_outbox select * from crud_employee where id = ?1")
                            .setParameter(1, saved.getId()).executeUpdate();
                }
                if ("drain".equals(gate)) {
                    hold(path, drain);
                } else if ("before".equals(gate)) {
                    hold(path, crash);
                }
                return new Registration(saved, false);
            });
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
