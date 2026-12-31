package probe.jpa;

import org.apache.commons.dbcp2.BasicDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.Locale;
import java.util.Objects;

public enum Database {
    POSTGRESQL("PostgreSQL", "17.6"),
    MYSQL("MySQL", "8.0.46"),
    MARIADB("MariaDB", "11.4.14");

    final String product;
    final String version;

    Database(String product, String version) {
        this.product = product;
        this.version = version;
    }

    DataSource dataSource() {
        String prefix = "JAKARTA_" + name();
        int port = Integer.parseInt(System.getenv(prefix + "_PORT"));
        String password = Objects.requireNonNull(System.getenv(prefix + "_PASSWORD"), prefix + "_PASSWORD");
        String url = "jdbc:" + name().toLowerCase(Locale.ROOT) + "://127.0.0.1:" + port + "/jakarta_probe";
        if (!Boolean.parseBoolean(System.getenv("JAKARTA_QUORUM"))) {
            return new DriverManagerDataSource(url, "probe", password);
        }
        // A prepared participant leaves its session, so the pool must be able to reuse that connection.
        BasicDataSource pool = new BasicDataSource();
        pool.setUrl(url);
        pool.setUsername("probe");
        pool.setPassword(password);
        pool.setMaxTotal(2);
        return new PreparedDataSource(pool, this);
    }
}
