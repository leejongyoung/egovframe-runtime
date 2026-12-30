package probe.jpa;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "probe.database=MYSQL")
class MySqlJpaTest extends DatabaseJpaTest {
}
