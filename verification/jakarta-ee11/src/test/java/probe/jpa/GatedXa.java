package probe.jpa;

import com.mysql.cj.jdbc.MysqlXADataSource;
import org.mariadb.jdbc.MariaDbDataSource;
import org.postgresql.xa.PGXADataSource;

import javax.sql.XAConnection;
import javax.sql.XADataSource;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;

/** The three drivers' own XA resources, observable at each two-phase boundary. */
final class GatedXa {
    interface Hook {
        void reached(Database database, String point) throws Exception;
    }

    static volatile Hook hook = (database, point) -> { };
    /** Drivers disagree on the code for a lost connection; only XAER_RMFAIL makes Narayana retry the branch. */
    static volatile boolean retryLostConnections;

    private GatedXa() {
    }

    static Class<? extends XADataSource> driver(Database database) {
        return switch (database) {
            case POSTGRESQL -> Postgres.class;
            case MYSQL -> MySql.class;
            case MARIADB -> MariaDb.class;
        };
    }

    private static XAConnection gate(Database database, XAConnection connection) throws SQLException {
        XAResource actual = connection.getXAResource();
        XAResource gated = proxy(XAResource.class, actual, database, null);
        return proxy(XAConnection.class, connection, database, gated);
    }

    private static <T> T proxy(Class<T> type, Object target, Database database, XAResource resource) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (resource != null && method.getName().equals("getXAResource")) {
                return resource;
            }
            if (method.getName().equals("commit")) {
                hook.reached(database, "commit");
            }
            try {
                Object result = method.invoke(target, args);
                if (method.getName().equals("prepare")) {
                    hook.reached(database, "prepared");
                } else if (method.getName().equals("commit")) {
                    hook.reached(database, "committed");
                }
                return result;
            } catch (InvocationTargetException error) {
                Throwable cause = error.getCause();
                if (cause instanceof XAException failure) {
                    String state = lostConnection(failure);
                    System.out.println("XA-FAILURE " + database + " " + method.getName() + " code="
                            + failure.errorCode + " lost=" + state + " " + failure + " <- " + failure.getCause());
                    if (retryLostConnections && state != null && failure.errorCode != XAException.XAER_RMFAIL) {
                        var retry = new XAException(XAException.XAER_RMFAIL);
                        retry.initCause(failure);
                        throw retry;
                    }
                }
                throw cause;
            }
        }));
    }

    private static String lostConnection(XAException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            // PostgreSQL says 57P01 to 57P03 rather than class 08 while the server itself is going away.
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("08...|57P0[123]")) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    public static final class Postgres extends PGXADataSource {
        @Override
        public XAConnection getXAConnection(String user, String password) throws SQLException {
            return gate(Database.POSTGRESQL, super.getXAConnection(user, password));
        }
    }

    public static final class MySql extends MysqlXADataSource {
        @Override
        public XAConnection getXAConnection() throws SQLException {
            return gate(Database.MYSQL, super.getXAConnection());
        }

        @Override
        public XAConnection getXAConnection(String user, String password) throws SQLException {
            return gate(Database.MYSQL, super.getXAConnection(user, password));
        }
    }

    public static final class MariaDb extends MariaDbDataSource {
        @Override
        public XAConnection getXAConnection() throws SQLException {
            return gate(Database.MARIADB, super.getXAConnection());
        }

        @Override
        public XAConnection getXAConnection(String user, String password) throws SQLException {
            return gate(Database.MARIADB, super.getXAConnection(user, password));
        }
    }
}
