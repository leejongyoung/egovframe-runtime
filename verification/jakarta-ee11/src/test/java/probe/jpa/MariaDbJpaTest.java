package probe.jpa;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "probe.database=MARIADB")
class MariaDbJpaTest extends DatabaseJpaTest {
}
