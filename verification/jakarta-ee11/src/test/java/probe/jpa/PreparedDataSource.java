package probe.jpa;

import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;

/** Test-only bridge for one unpooled Hibernate connection per local JPA transaction. */
final class PreparedDataSource extends DelegatingDataSource {
    private final boolean postgres;

    PreparedDataSource(DataSource target, Database database) {
        super(target);
        postgres = database == Database.POSTGRESQL;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                new Participant(super.getConnection(), postgres));
    }

    static Participant participant(Connection connection) {
        return (Participant) Proxy.getInvocationHandler(connection);
    }

    static final class Participant implements InvocationHandler {
        private final Connection jdbc;
        private final boolean postgres;
        private String xid;
        private Runnable decision;

        Participant(Connection jdbc, boolean postgres) {
            this.jdbc = jdbc;
            this.postgres = postgres;
        }

        private void sql(String statement) throws SQLException {
            try (var command = jdbc.createStatement()) {
                command.execute(statement);
            }
        }

        void begin(String key) throws SQLException {
            if (jdbc.getAutoCommit() || xid != null || !key.matches("sync-[a-z]+")) {
                throw new SQLException("Expected one transaction-bound operation");
            }
            xid = "'" + key + "'";
            if (!postgres) {
                sql("XA START " + xid);
            }
        }

        void onPrepared(Runnable callback) {
            if (xid == null || decision != null) {
                throw new IllegalStateException("Unexpected JPA transaction scope");
            }
            decision = callback;
        }

        private void complete(boolean commit) throws SQLException {
            String id = xid;
            xid = null;
            if (!postgres) {
                sql("XA END " + id);
            }
            if (!commit || decision == null) {
                // An exception, rollback-only status or a read-only duplicate cannot produce a decision.
                if (postgres) {
                    jdbc.rollback();
                } else {
                    sql("XA ROLLBACK " + id);
                }
                return;
            }
            sql((postgres ? "PREPARE TRANSACTION " : "XA PREPARE ") + id);
            // From here on, connection cleanup cannot roll back a detached participant.
            // If the caller disappears, the next coordinator must consult the quorum.
            decision.run();
            if (postgres) {
                // COMMIT PREPARED must run outside a new JDBC transaction.
                jdbc.setAutoCommit(true);
            }
            sql((postgres ? "COMMIT PREPARED " : "XA COMMIT ") + id);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (xid != null && method.getParameterCount() == 0
                    && (method.getName().equals("commit") || method.getName().equals("rollback"))) {
                complete(method.getName().equals("commit"));
                return null;
            }
            try {
                return method.invoke(jdbc, args);
            } catch (InvocationTargetException error) {
                throw error.getCause();
            }
        }
    }
}
