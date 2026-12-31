package probe.jpa;

import com.arjuna.ats.arjuna.common.ObjectStoreEnvironmentBean;
import com.arjuna.ats.arjuna.common.Uid;
import com.arjuna.ats.arjuna.exceptions.ObjectStoreException;
import com.arjuna.ats.arjuna.state.OutputObjectState;
import com.arjuna.ats.internal.arjuna.objectstore.jdbc.JDBCStore;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;

/**
 * Narayana 7.3.4 reports a state as written even when the connection commit behind it failed, so a coordinator
 * would commit its branches on a decision nobody stored. Here a failed commit is a failed write.
 */
public final class StrictJdbcStore extends JDBCStore {
    private static final ThreadLocal<Boolean> COMMIT_FAILED = new ThreadLocal<>();

    public StrictJdbcStore(ObjectStoreEnvironmentBean environment) throws ObjectStoreException {
        super(environment);
    }

    static DataSource watch(DataSource source) {
        return proxy(DataSource.class, source);
    }

    private static <T> T proxy(Class<T> type, Object target) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            try {
                Object result = method.invoke(target, args);
                return result instanceof Connection ? proxy(Connection.class, result) : result;
            } catch (InvocationTargetException error) {
                if (method.getName().equals("commit")) {
                    COMMIT_FAILED.set(true);
                }
                throw error.getCause();
            }
        }));
    }

    @Override
    public boolean write_committed(Uid uid, String type, OutputObjectState state) throws ObjectStoreException {
        COMMIT_FAILED.remove();
        return super.write_committed(uid, type, state) && COMMIT_FAILED.get() == null;
    }
}
