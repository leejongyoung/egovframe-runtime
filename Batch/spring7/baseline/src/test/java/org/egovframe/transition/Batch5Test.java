package org.egovframe.transition;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobInterruptedException;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecutionListener;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobLauncher;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JobRepositoryFactoryBean;
import org.springframework.batch.core.scope.StepScope;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ExecutionContext;
import org.springframework.batch.item.ItemStreamReader;
import org.springframework.batch.item.ItemStreamWriter;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Batch5Test {
    private static DriverManagerDataSource db;
    private static DataSourceTransactionManager tx;
    private static JobRepository repository;
    private static TaskExecutorJobLauncher launcher;

    @BeforeAll
    static void initialize() throws Exception {
        db = new DriverManagerDataSource(System.getenv("SPRING_DATASOURCE_URL"),
                System.getenv("PGUSER"), System.getenv("PGPASSWORD"));
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql"))
                .execute(db);
        tx = new DataSourceTransactionManager(db);
        var factory = new JobRepositoryFactoryBean();
        factory.setDataSource(db);
        factory.setTransactionManager(tx);
        factory.afterPropertiesSet();
        repository = factory.getObject();
        launcher = new TaskExecutorJobLauncher();
        launcher.setJobRepository(repository);
        launcher.afterPropertiesSet();
    }

    @Test
    @SuppressWarnings("unchecked")
    void leaveCustomXmlExportAtFirstCommit() throws Exception {
        Path output = Path.of("target", "receipts.txt").toAbsolutePath();
        var parameters = new JobParametersBuilder().addString("output", output.toString()).toJobParameters();
        URL jar = Path.of("target", "customer.jar").toUri().toURL();
        try (var original = new URLClassLoader(new URL[] {jar}, getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals("org.egovframe.transition.ReceiptWriter") || name.startsWith("org.egovframe.customer.")) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
                return super.loadClass(name, resolve);
            }
        }; var beans = new GenericApplicationContext()) {
            beans.setClassLoader(original);
            beans.getBeanFactory().registerSingleton("dataSource", db);
            beans.getBeanFactory().registerScope("step", new StepScope());
            new XmlBeanDefinitionReader(beans).loadBeanDefinitions("classpath:custom-batch5.xml", "classpath:customer-reader.xml");
            beans.refresh();
            ItemStreamReader<String> reader = beans.getBean("cityReader", ItemStreamReader.class);
            ItemStreamWriter<String> writer = beans.getBean("receipts", ItemStreamWriter.class);
            var step = new StepBuilder("export", repository).<String, String>chunk(2, tx)
                    .reader(reader).listener((StepExecutionListener) reader).processor(city -> {
                        if ("인천".equals(city)) {
                            throw new IllegalStateException("중단");
                        }
                        return city;
                    }).writer(writer).build();
            var job = new JobBuilder("receipts", repository).start(step).build();
            var failed = launcher.run(job, parameters);
            assertEquals(BatchStatus.FAILED, failed.getStatus());
            assertEquals(List.of("1:서울", "2:부산"), Files.readAllLines(output));
            var state = repository.getLastStepExecution(failed.getJobInstance(), "export").getExecutionContext();
            assertEquals(2, state.getInt("sales.cursor.read.count"));
            assertEquals(2, state.getInt("org.springframework.batch.item.export.cities"));
            assertEquals(2, state.getInt("receipts.sequence"));
            assertEquals(2L, state.getLong("sales.output.written"));
            assertEquals(Files.size(output), state.getLong("sales.output.current.count"));
        }
    }

    @Test
    void leaveOneStoppedAndOneCompletedInstance() throws Exception {
        var jdbc = new JdbcTemplate(db);
        jdbc.execute("create table deliveries (day_id bigint, item integer, primary key(day_id, item))");
        var step = new StepBuilder("deliver", repository).tasklet((contribution, context) -> {
            var execution = contribution.getStepExecution();
            long day = execution.getJobParameters().getLong("day");
            var checkpoint = execution.getExecutionContext();
            int next = checkpoint.getInt("next", 1);
            if (day == 1 && next == 2) {
                throw new JobInterruptedException("첫 항목 커밋 후 중단");
            }
            jdbc.update("insert into deliveries values (?, ?)", day, next);
            checkpoint.putInt("next", next + 1);
            return next == 2 ? RepeatStatus.FINISHED : RepeatStatus.CONTINUABLE;
        }, tx).build();
        var job = new JobBuilder("dispatch", repository).start(step).build();
        for (long day : new long[] {1, 2}) {
            var parameters = new JobParametersBuilder().addString("region", "서울").addLong("day", day)
                    .addString("request", "old", false).toJobParameters();
            var execution = launcher.run(job, parameters);
            assertEquals(day == 1 ? BatchStatus.STOPPED : BatchStatus.COMPLETED, execution.getStatus());
            assertEquals(day, jdbc.queryForObject("select count(*) from deliveries where day_id=?", Long.class, day));
        }
    }
}

// 사용자 빈의 번호와 파일 위치는 별도의 체크포인트입니다.
class ReceiptWriter implements ItemStreamWriter<String> {
    private final ItemStreamWriter<String> output;
    private int sequence;

    ReceiptWriter(ItemStreamWriter<String> output) {
        this.output = output;
    }

    @Override public void open(ExecutionContext state) {
        if (getClass().getSigners() == null || getClass().getPackage().isSealed()) {
            throw new IllegalStateException("작성기 서명 또는 패키지 상태 불일치");
        }
        sequence = state.getInt("receipts.sequence", 0);
        output.open(state);
    }

    @Override public void write(Chunk<? extends String> items) throws Exception {
        Chunk<String> numbered = new Chunk<>();
        items.forEach(city -> numbered.add(++sequence + ":" + city));
        output.write(numbered);
    }

    @Override public void update(ExecutionContext state) {
        output.update(state);
        state.putInt("receipts.sequence", sequence);
    }

    @Override public void close() {
        output.close();
    }
}
