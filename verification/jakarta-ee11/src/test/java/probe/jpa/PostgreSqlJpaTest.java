package probe.jpa;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "probe.database=POSTGRESQL")
class PostgreSqlJpaTest extends DatabaseJpaTest {
}
