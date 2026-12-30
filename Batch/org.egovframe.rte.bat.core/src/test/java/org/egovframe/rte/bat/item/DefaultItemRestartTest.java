package org.egovframe.rte.bat.item;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.scope.StepScope;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DefaultItemRestartTest {
    private static final String STEP = "transfer";
    private static final List<String> ROWS = List.of("01서울", "02부산", "03대구", "04인천", "05광주", "06대전", "07울산");
    private static final String DB = "jdbcDb";
    private static final String CSV = "delimitedFile";
    private static final String FIXED = "fixedLengthFile";

    public static class Row {
        private String code;
        private String label;
        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
    }

    @TempDir Path dir;
    private EmbeddedDatabase db;
    private JobParameters parameters;
    private Path output;
    private List<String> lines;

    @AfterEach
    void shutdown() {
        if (db != null) {
            db.shutdown();
        }
    }

    private void prepare(String type) throws Exception {
        db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.HSQL)
                .addScript("classpath:org/springframework/batch/core/schema-hsqldb.sql").build();
        var args = new JobParametersBuilder().addString("transfer.reader.resource.type", type)
                .addString("transfer.writer.resource.type", type).addString("transfer.reader.vo.type", Row.class.getName());
        if (DB.equals(type)) {
            var sql = new JdbcTemplate(db);
            sql.execute("create table src(code varchar(2) primary key, label varchar(10))");
            sql.execute("create table dest(code varchar(2) primary key, label varchar(10))");
            for (String row : ROWS) {
                sql.update("insert into src values (?, ?)", row.substring(0, 2), row.substring(2));
            }
            sql.update("insert into src values ('00', 'A&B')");
            args.addString("transfer.reader.sql", "select code,label from src where label <> ? order by code")
                    .addString("transfer.reader.params", "A&B").addString("transfer.writer.params", "label,code")
                    .addString("transfer.writer.sql", "insert into dest(label,code) values (?, ?)");
        } else {
            Path input = dir.resolve("입력 & 원본.txt");
            output = dir.resolve("출력 & 결과.txt");
            lines = ROWS;
            if (CSV.equals(type)) {
                lines = ROWS.stream().map(row -> row.substring(0, 2) + "&" + row.substring(2)).toList();
                args.addString("transfer.reader.delimiter", "&").addString("transfer.writer.delimiter", "&");
            } else {
                args.addString("transfer.reader.columns", "1-2,3-4").addString("transfer.writer.field.ranges", "2,2");
            }
            Files.write(input, lines);
            args.addString("transfer.reader.resource.name", input.toString()).addString("transfer.writer.resource.name", output.toString())
                    .addString("transfer.reader.field.names", "code,label").addString("transfer.writer.field.names", "code,label");
        }
        parameters = args.toJobParameters();
    }

    private StepExecution configuration() {
        return new StepExecution(1L, STEP, new JobExecution(1L, new JobInstance(1L, "copy"), parameters));
    }

    @SuppressWarnings("unchecked")
    private JobExecution run(boolean xml, JobExecution previous, String stopAt) throws Exception {
        var tx = new DataSourceTransactionManager(db);
        var factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(db);
        factory.setTransactionManager(tx);
        factory.afterPropertiesSet();
        JobRepository repository = factory.getObject();
        var directReader = new DefaultItemReader<Row>();
        var directWriter = new DefaultItemWriter<Row>();
        directReader.setDataSource(db);
        directWriter.setDataSource(db);
        ItemStreamReader<Row> reader = directReader;
        ItemWriter<Row> writer = directWriter;
        try (var beans = new GenericApplicationContext()) {
            if (xml) {
                directReader.beforeStep(configuration());
                directWriter.beforeStep(configuration());
                String definitions = """
                        <beans xmlns="http://www.springframework.org/schema/beans" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                               xsi:schemaLocation="http://www.springframework.org/schema/beans https://www.springframework.org/schema/beans/spring-beans.xsd">
                          %s%s
                        </beans>
                        """.formatted(directReader.xmlConfig(), directWriter.xmlConfig());
                beans.getBeanFactory().registerSingleton("dataSource", db);
                beans.addBeanFactoryPostProcessor(new StepScope());
                new XmlBeanDefinitionReader(beans).loadBeanDefinitions(new ByteArrayResource(definitions.getBytes(StandardCharsets.UTF_8)));
                beans.refresh();
                reader = beans.getBean("transfer.reader", ItemStreamReader.class);
                writer = beans.getBean("transfer.writer", ItemWriter.class);
            }
            var step = new StepBuilder(STEP, repository).<Row, Row>chunk(3).transactionManager(tx)
                    .reader(reader).processor(row -> {
                        if (row.code.equals(stopAt)) {
                            throw new IllegalStateException("stop at " + stopAt);
                        }
                        return row;
                    }).writer(writer).build();
            var job = new JobBuilder("copy", repository).start(step).build();
            var registry = new MapJobRegistry();
            registry.register(job);
            var operator = new TaskExecutorJobOperator();
            operator.setJobRepository(repository);
            operator.setJobRegistry(registry);
            operator.afterPropertiesSet();
            var execution = previous == null ? operator.start(job, parameters)
                    : operator.restart(repository.getJobExecution(previous.getId()));
            assertEquals(stopAt == null ? BatchStatus.COMPLETED : BatchStatus.FAILED, execution.getStatus(),
                    () -> execution.getAllFailureExceptions().toString());
            if (previous != null) {
                assertEquals(previous.getJobInstance().getId(), execution.getJobInstance().getId());
                assertNotEquals(previous.getId(), execution.getId());
            }
            StepExecution saved = repository.getStepExecution(execution.getStepExecutions().iterator().next().getId());
            assertEquals(stopAt == null ? 1 : 3, saved.getWriteCount());
            if (stopAt != null) {
                assertTrue(saved.getRollbackCount() > 0);
                assertTrue(execution.getAllFailureExceptions().stream().map(NestedExceptionUtils::getMostSpecificCause)
                        .anyMatch(cause -> cause instanceof IllegalStateException && ("stop at " + stopAt).equals(cause.getMessage())),
                        () -> execution.getAllFailureExceptions().toString());
            }
            int committed = stopAt == null ? 7 : (previous == null ? 3 : 6);
            if (output == null) {
                assertEquals(ROWS.subList(0, committed), new JdbcTemplate(db).query("select code,label from dest order by code",
                        (rs, i) -> rs.getString(1) + rs.getString(2)));
            } else {
                assertEquals(lines.subList(0, committed), Files.readAllLines(output));
            }
            return execution;
        }
    }

    private void alternate(String type, boolean xmlFirst) throws Exception {
        prepare(type);
        var first = run(xmlFirst, null, "05");
        var second = run(!xmlFirst, first, "07");
        run(xmlFirst, second, null);
    }

    @Test void delimitedDirectXmlDirect() throws Exception { alternate(CSV, false); }
    @Test void delimitedXmlDirectXml() throws Exception { alternate(CSV, true); }
    @Test void fixedDirectXmlDirect() throws Exception { alternate(FIXED, false); }
    @Test void fixedXmlDirectXml() throws Exception { alternate(FIXED, true); }
    @Test void jdbcDirectXmlDirect() throws Exception { alternate(DB, false); }
    @Test void jdbcXmlDirectXml() throws Exception { alternate(DB, true); }

    @Test
    void legacyFilePositionsStayInTheirOriginalNamespace() throws Exception {
        prepare(CSV);
        for (boolean scoped : new boolean[]{false, true}) {
            String readerKey = scoped ? "scopedTarget.transfer.reader" : "FlatFileItemReader";
            String writerKey = scoped ? "scopedTarget.transfer.writer" : "FlatFileItemWriter";
            var context = new ExecutionContext();
            Files.write(output, lines.subList(0, 3));
            context.putInt(readerKey + ".read.count", 3);
            context.putLong(writerKey + ".current.count", Files.size(output));
            context.putLong(writerKey + ".written", 3);
            Files.writeString(output, "uncommitted", StandardOpenOption.APPEND);
            for (int position = 4; position <= 5; position++) {
                var reader = new DefaultItemReader<Row>();
                var writer = new DefaultItemWriter<Row>();
                reader.beforeStep(configuration());
                writer.beforeStep(configuration());
                try {
                    reader.open(context);
                    writer.open(context);
                    Row next = reader.read();
                    assertEquals("0" + position, next.code);
                    writer.write(new Chunk<>(next));
                    reader.update(context);
                    writer.update(context);
                } finally {
                    reader.close();
                    writer.close();
                }
                assertEquals(lines.subList(0, position), Files.readAllLines(output));
                assertEquals(position, context.getInt(readerKey + ".read.count"));
                assertEquals(Files.size(output), context.getLong(writerKey + ".current.count"));
                assertEquals(position, context.getLong(writerKey + ".written"));
            }
        }
    }

    @Test
    void legacyJdbcCursorSkipsCommittedRowsAndRejectsAmbiguousCounts() throws Exception {
        prepare(DB);
        var context = new ExecutionContext();
        context.putInt("JdbcCursorItemReader.read.count", 3);
        var reader = new DefaultItemReader<Row>();
        reader.setDataSource(db);
        reader.beforeStep(configuration());
        try {
            reader.open(context);
            assertEquals("04", reader.read().code);
        } finally {
            reader.close();
        }
        context.putInt("transfer.reader.read.count", 1);
        assertThrows(ItemStreamException.class, () -> reader.open(context));
    }

    @Test
    void incompleteOrConflictingWriterPositionDoesNotTouchOutput() throws Exception {
        prepare(CSV);
        Files.write(output, lines);
        var writer = new DefaultItemWriter<Row>();
        writer.beforeStep(configuration());
        var context = new ExecutionContext();
        context.putLong("FlatFileItemWriter.written", 1);
        assertThrows(ItemStreamException.class, () -> writer.open(context));
        context.putLong("FlatFileItemWriter.current.count", 1);
        context.putLong("transfer.writer.current.count", 0);
        context.putLong("transfer.writer.written", 0);
        assertThrows(ItemStreamException.class, () -> writer.open(context));
        assertEquals(lines, Files.readAllLines(output));
    }
}
