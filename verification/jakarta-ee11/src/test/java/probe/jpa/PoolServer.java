package probe.jpa;

import com.arjuna.ats.arjuna.recovery.RecoveryManager;
import com.arjuna.ats.internal.arjuna.objectstore.jdbc.JDBCStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.commons.dbcp2.BasicDataSource;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Keeps one set of pools alive while the runner breaks and restores the databases behind them. */
public final class PoolServer {
    private static final Duration WAIT = Duration.ofSeconds(3);

    private final Map<String, PooledJta.Staff> writers = new LinkedHashMap<>();
    private final Map<Database, DataSource> pools = new EnumMap<>(Database.class);
    private RecoveryManager recovery;

    private volatile String armed;
    private volatile String held;
    private volatile CountDownLatch gate = new CountDownLatch(0);

    private static String url(Database database) {
        // Without a socket timeout a silent peer would hold a pooled connection forever.
        return PooledJta.url(database) + (database == Database.POSTGRESQL
                ? "?connectTimeout=2&loginTimeout=2&socketTimeout=2" : "?connectTimeout=2000&socketTimeout=2000");
    }

    private DataSource local(String mode, Database database) {
        if (mode.equals("hikari")) {
            var pool = new HikariDataSource();
            pool.setJdbcUrl(url(database));
            pool.setUsername("probe");
            pool.setPassword(PooledJta.password(database));
            pool.setMaximumPoolSize(PooledJta.POOL);
            pool.setConnectionTimeout(WAIT.toMillis());
            return pool;
        }
        var pool = new BasicDataSource();
        pool.setUrl(url(database));
        pool.setUsername("probe");
        pool.setPassword(PooledJta.password(database));
        pool.setMaxTotal(PooledJta.POOL);
        pool.setMaxWait(WAIT);
        if (!mode.endsWith("-default")) {
            pool.setValidationQueryTimeout(Duration.ofSeconds(2));
        }
        return pool;
    }

    private void coordinated(boolean hardened, Path store) throws SQLException {
        PGSimpleDataSource logs = null;
        String port = System.getenv("JAKARTA_LOG_PORT");
        if (port != null) {
            logs = new PGSimpleDataSource();
            logs.setUrl("jdbc:postgresql://127.0.0.1:" + Integer.parseInt(port) + "/jakarta_probe?connectTimeout=2");
            logs.setUser("probe");
            logs.setPassword(System.getenv("JAKARTA_LOG_PASSWORD"));
        }
        if (hardened && logs != null) {
            PooledJta.configure(store, StrictJdbcStore.watch(logs), StrictJdbcStore.class);
        } else {
            PooledJta.configure(store, logs, JDBCStore.class);
        }
        recovery = RecoveryManager.manager(RecoveryManager.DIRECT_MANAGEMENT);
        recovery.initialize();
        GatedXa.hook = this::reached;
        GatedXa.retryLostConnections = hardened;
        var registry = new PooledJta.Registry();
        for (Database database : Database.values()) {
            pools.put(database, PooledJta.pool(database, url(database), WAIT, hardened, registry));
        }
        writers.put("ALL", PooledJta.open(pools, true).getBean(PooledJta.Staff.class));
    }

    /** A connection lost to the outage would leave fewer than the maximum available at once. */
    private Map<String, Integer> capacity() throws SQLException {
        var result = new LinkedHashMap<String, Integer>();
        for (var entry : pools.entrySet()) {
            var borrowed = new ArrayList<Connection>();
            try {
                while (borrowed.size() < PooledJta.POOL) {
                    var connection = entry.getValue().getConnection();
                    borrowed.add(connection);
                    try (var statement = connection.createStatement()) {
                        statement.execute("SELECT 1");
                    }
                }
            } finally {
                for (Connection connection : borrowed) {
                    connection.close();
                }
            }
            result.put(entry.getKey().name(), borrowed.size());
        }
        return result;
    }

    private void reached(Database database, String point) throws InterruptedException {
        String here = database + "-" + point;
        if (!here.equals(armed)) {
            return;
        }
        armed = null;
        held = here;
        if (!gate.await(2, TimeUnit.MINUTES)) {
            throw new IllegalStateException("The runner did not release " + here);
        }
        held = null;
    }

    private static String describe(Throwable error) {
        Throwable root = error;
        String state = "-";
        while (true) {
            if (root instanceof SQLException sql && sql.getSQLState() != null) {
                state = sql.getSQLState();
            }
            if (root.getCause() == null) {
                return error.getClass().getSimpleName() + "/" + root.getClass().getSimpleName() + "/" + state;
            }
            root = root.getCause();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String[] parts = exchange.getRequestURI().getPath().split("/");
            int status = 200;
            Object answer = "ok";
            try {
                switch (parts[1]) {
                    case "write" -> writers.get(parts[2]).add(parts[3]);
                    case "capacity" -> answer = capacity();
                    case "scan" -> recovery.scan();
                    case "arm" -> {
                        gate = new CountDownLatch(1);
                        armed = parts[2];
                    }
                    case "held" -> answer = String.valueOf(held);
                    case "release" -> gate.countDown();
                    default -> throw new IllegalArgumentException(parts[1]);
                }
            } catch (RuntimeException | SQLException error) {
                status = 503;
                answer = describe(error);
            }
            byte[] body = JsonMapper.shared().writeValueAsString(answer).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    /** args: dbcp, hikari or jta, with "-default" for the settings each library ships; ready file; log directory. */
    public static void main(String[] args) throws Exception {
        var instance = new PoolServer();
        if (args[0].startsWith("jta")) {
            instance.coordinated(!args[0].endsWith("-default"), Path.of(args[2]));
        } else {
            for (Database database : Database.values()) {
                instance.pools.put(database, instance.local(args[0], database));
                var context = PooledJta.open(Map.of(database, instance.pools.get(database)), false);
                instance.writers.put(database.name(), context.getBean(PooledJta.Staff.class));
            }
        }
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.createContext("/", instance::handle);
        server.start();
        Files.writeString(Path.of(args[1]), Integer.toString(server.getAddress().getPort()));
    }
}
