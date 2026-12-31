package org.egovframe.transition;

import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.egovframe.rte.bat.core.item.composite.reader.EgovCompositeCursorReader;
import org.egovframe.rte.bat.core.item.database.EgovJdbcBatchItemWriter;
import org.egovframe.rte.bat.core.item.database.EgovMyBatisBatchItemWriter;
import org.egovframe.rte.bat.core.item.database.support.EgovMethodMapItemPreparedStatementSetter;
import org.egovframe.rte.bat.core.item.file.EgovFlatFileByteReader;
import org.egovframe.rte.bat.core.item.file.EgovIndexFileReader;
import org.egovframe.rte.bat.core.item.file.EgovIndexFileWriter;
import org.egovframe.rte.bat.core.item.file.mapping.EgovByteLineMapper;
import org.egovframe.rte.bat.core.item.file.mapping.EgovDefaultLineMapper;
import org.egovframe.rte.bat.core.item.file.mapping.EgovObjectMapper;
import org.egovframe.rte.bat.core.item.file.transform.EgovDelimitedLineTokenizer;
import org.egovframe.rte.bat.core.item.file.transform.EgovEscapableDelimitedLineTokenizer;
import org.egovframe.rte.bat.core.item.file.transform.EgovLineTokenizer;
import org.egovframe.rte.bat.core.launch.support.EgovBatchRunner;
import org.egovframe.rte.bat.core.operation.EgovBatchSummaryListener;
import org.egovframe.rte.bat.core.operation.EgovJobExecutionPolicyLauncher;
import org.egovframe.rte.bat.core.operation.lock.EgovJdbcResourceLock;
import org.egovframe.rte.bat.core.operation.lock.EgovResourceLockException;
import org.egovframe.rte.bat.core.operation.lock.EgovResourceLockStepListener;
import org.egovframe.rte.bat.core.step.TaskletShellStep;
import org.egovframe.rte.bat.support.EgovJobVariableListener;
import org.egovframe.rte.bat.support.EgovStepVariableListener;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.builder.FlowBuilder;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.flow.support.SimpleFlow;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobInstanceAlreadyExistsException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.support.JobOperatorFactoryBean;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.item.ItemStreamWriter;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.mapping.DefaultLineMapper;
import org.springframework.batch.infrastructure.item.file.mapping.PassThroughLineMapper;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineTokenizer;
import org.springframework.batch.infrastructure.item.file.transform.PassThroughLineAggregator;
import org.springframework.batch.infrastructure.item.support.ListItemReader;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.SpringVersion;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@SpringBootTest
@Isolated
class Batch6Test {
    @Autowired JobRepository repository;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired EgovJobExecutionPolicyLauncher policy;

    @BeforeAll
    static void migrate(@Autowired DataSource db) {
        new ResourceDatabasePopulator(new ClassPathResource(
                "org/springframework/batch/core/migration/6.0/migration-postgresql.sql")).execute(db);
        assertThat(SpringBootVersion.getVersion()).isEqualTo(System.getProperty("boot.version"));
        assertThat(SpringVersion.getVersion()).startsWith("7.");
        System.out.printf("JVM %s Boot %s Spring %s Batch %s Data JPA %s Hibernate %s Integration %s%n",
                Runtime.version(), SpringBootVersion.getVersion(), SpringVersion.getVersion(),
                Job.class.getPackage().getImplementationVersion(),
                org.springframework.data.jpa.repository.JpaRepository.class.getPackage().getImplementationVersion(),
                org.hibernate.Version.getVersionString(),
                org.springframework.integration.channel.DirectChannel.class.getPackage().getImplementationVersion());
    }

    public static class Entry {
        private int item;
        private String label;

        public int getItem() { return item; }
        public void setItem(int item) { this.item = item; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
    }

    @Test
    @SuppressWarnings("unchecked")
    void bootResumesBatch5FilesWithoutCustomReader(@Autowired ApplicationContext application, @TempDir Path dir)
            throws Exception {
        Path input = Files.write(dir.resolve("input.txt"), List.of("1|서울", "2|부산"));
        Path output = Files.write(dir.resolve("output.txt"), List.of("1|서울"));
        var params = new JobParametersBuilder().addString("input", input.toString())
                .addString("output", output.toString()).toJobParameters();
        var step = new StepExecution(1L, "copy", new JobExecution(1L, new JobInstance(1L, "copy"), params));
        var checkpoint = step.getExecutionContext();
        checkpoint.putInt("FlatFileItemReader.read.count", 1);
        checkpoint.putLong("FlatFileItemWriter.current.count", Files.size(output));
        checkpoint.putLong("FlatFileItemWriter.written", 1);
        Files.writeString(output, "미커밋", StandardOpenOption.APPEND);
        StepSynchronizationManager.register(step);
        try {
            ItemStreamReader<Entry> reader = application.getBean("copy.reader", ItemStreamReader.class);
            ItemStreamWriter<Entry> writer = application.getBean("copy.writer", ItemStreamWriter.class);
            try {
                reader.open(checkpoint);
                writer.open(checkpoint);
                Entry next = reader.read();
                assertThat(next.getItem()).isEqualTo(2);
                writer.write(new Chunk<>(next));
                reader.update(checkpoint);
                writer.update(checkpoint);
            } finally {
                try {
                    writer.close();
                } finally {
                    reader.close();
                }
            }
        } finally {
            StepSynchronizationManager.release();
        }
        assertThat(Files.readAllLines(output)).containsExactly("1|서울", "2|부산");
        assertThat(checkpoint.getInt("FlatFileItemReader.read.count")).isEqualTo(2);
        assertThat(checkpoint.getLong("FlatFileItemWriter.current.count")).isEqualTo(Files.size(output));
        assertThat(checkpoint.getLong("FlatFileItemWriter.written")).isEqualTo(2);
    }

    @Test
    void importedBatch5CursorResumesDirectCheckpoint(@Autowired ApplicationContext application) throws Exception {
        resumeCursor(application, "legacy");
    }

    @Test
    void bootAutomaticallyResumesOldBatch6Xml(@Autowired ApplicationContext application) throws Exception {
        resumeCursor(application, "previous");
    }

    private void resumeCursor(ApplicationContext application, String name) throws Exception {
        var job = new JobExecution(1L, new JobInstance(1L, name), new JobParametersBuilder().toJobParameters());
        var step = new StepExecution(1L, name, job);
        var checkpoint = step.getExecutionContext();
        checkpoint.putInt("JdbcCursorItemReader.read.count", 1);
        StepSynchronizationManager.register(step);
        try {
            var cursor = application.getBean(name + ".reader", ItemStreamReader.class);
            try {
                cursor.open(checkpoint);
                assertThat(((Entry) cursor.read()).item).isEqualTo(2);
                cursor.update(checkpoint);
                assertThat(checkpoint.getInt("JdbcCursorItemReader.read.count")).isEqualTo(2);
            } finally {
                cursor.close();
            }
        } finally {
            StepSynchronizationManager.release();
        }
    }

    @AfterAll
    static void restoreDistributionPoints() throws Exception {
        Batch5BinaryTest.publish("issuer", "current");
        Batch5BinaryTest.publish("bridge", "bridge");
        for (String name : List.of("issuer", "foreign", "bridge", "root")) {
            Batch5BinaryTest.witness(name, name.equals("issuer") ? "current" : name);
            Batch5BinaryTest.commitList(name, name.equals("issuer") ? "current" : name);
            Files.copy(Batch5BinaryTest.list(name.equals("issuer") ? "current" : name),
                    Path.of("baseline", "target", "live", name + ".crl"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumeBatch5CustomWriterAndNamedDelegates(@Autowired ApplicationContext application) throws Exception {
        Path output = Path.of("baseline", "target", "receipts.txt").toAbsolutePath();
        var params = new JobParametersBuilder().addString("output", output.toString()).toJobParameters();
        var failed = repository.getLastJobExecution("receipts", params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(Files.readAllLines(output)).containsExactly("1:서울", "2:부산");
        ItemStreamReader<String> reader = application.getBean("cityReader", ItemStreamReader.class);
        ItemStreamWriter<String> writer = application.getBean("receipts", ItemStreamWriter.class);
        var previous = repository.getLastStepExecution(failed.getJobInstance(), "export");
        var checkpoint = previous.getExecutionContext();
        Files.writeString(output, "미커밋", StandardOpenOption.APPEND);
        String before = Files.readString(output);
        StepSynchronizationManager.register(previous);
        String trusted = System.getProperty(Batch5BinaryTest.TRUSTED);
        try {
            // 스텝 프록시를 정상적으로 만든 뒤 허용 목록이 바뀐 실행기를 재현합니다.
            reader.toString();
            writer.toString();
            System.setProperty(Batch5BinaryTest.TRUSTED, Batch5BinaryTest.fingerprint("other"));
            assertThatThrownBy(() -> ((StepExecutionListener) reader).beforeStep(previous))
                    .isInstanceOf(SecurityException.class).hasMessageContaining("허용되지 않은");
            assertThatThrownBy(() -> writer.open(checkpoint))
                    .isInstanceOf(SecurityException.class).hasMessageContaining("허용되지 않은");
            assertThat(Files.readString(output)).isEqualTo(before);
            assertThat(checkpoint.getInt("receipts.sequence")).isEqualTo(2);
            assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
        } finally {
            System.setProperty(Batch5BinaryTest.TRUSTED, trusted);
            StepSynchronizationManager.release();
        }
        var step = new StepBuilder("export", repository).<String, String>chunk(2)
                .transactionManager(transactions).reader(reader).listener((StepExecutionListener) reader).writer(writer).build();
        var job = new JobBuilder("receipts", repository).start(step).build();
        // 실행기를 유지한 채 전체 이력 볼륨을 잃어도 과거 HTTP 목록으로 새 기준을 만들지 않습니다.
        Path history = Path.of(System.getProperty(Batch5BinaryTest.HISTORY));
        Files.move(history, history.resolveSibling("lost-crl-history"));
        Batch5BinaryTest.publish("issuer", "revoked");
        assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                .hasMessageContaining("최신 CRL과 일치하지 않습니다");
        assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
        assertThat(Files.readString(output)).isEqualTo(before);
        assertThat(checkpoint.getInt("receipts.sequence")).isEqualTo(2);
        // 발급처의 HTTPS 원본도 과거 버전으로 되돌아간 경우를 재현합니다.
        Batch5BinaryTest.publish("issuer", "current");
        // 운영자가 주소를 지정하지 않아도 인증서에 서명된 각 배포 지점의 변경을 반영합니다.
        for (String name : List.of("issuer", "foreign", "bridge", "root")) {
            Path live = Path.of("baseline", "target", "live", name + ".crl");
            String current = name.equals("issuer") ? "current" : name;
            try {
                String revoked = switch (name) {
                    case "issuer" -> "revoked";
                    case "foreign" -> "partner-revoked";
                    default -> name + "-revoked";
                };
                String reason = name.equals("bridge") || name.equals("root") ? "폐기된 중간 인증기관" : "폐기된 인증서";
                // 두 배포처와 원장이 모두 구버전이고 원장만 이번 요청에 새 서명을 붙인 경우입니다.
                Batch5BinaryTest.activate(name, revoked);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("발행 승인 증명이 없거나 원장 CRL과 일치하지 않습니다");
                assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
                assertThat(repository.getLastStepExecution(failed.getJobInstance(), "export").getExecutionContext()
                        .getInt("receipts.sequence")).isEqualTo(2);
                assertThat(Files.readString(output)).isEqualTo(before);
                // 폐기 전 키를 백업에서 복원해 이번 난수에 정상 서명해도 운영 승인서는 별도로 유지됩니다.
                Batch5BinaryTest.restoreSigningKey(name, current);
                Files.move(history, history.resolveSibling("lost-before-restore-" + name));
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("현재 발행 승인서와 다른 CRL 또는 전용 키");
                assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
                assertThat(repository.getLastStepExecution(failed.getJobInstance(), "export").getExecutionContext()
                        .getInt("receipts.sequence")).isEqualTo(2);
                assertThat(Files.readString(output)).isEqualTo(before);
                // 양쪽의 서명·유효기간·내용이 모두 정상이지만 발행 원장이 이미 폐기를 확정한 경우입니다.
                Batch5BinaryTest.commitList(name, revoked);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("두 배포처의 CRL이 발행 원장보다 오래됐습니다");
                assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
                assertThat(repository.getLastStepExecution(failed.getJobInstance(), "export").getExecutionContext()
                        .getInt("receipts.sequence")).isEqualTo(2);
                assertThat(Files.readString(output)).isEqualTo(before);
                Batch5BinaryTest.commitList(name, current);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("과거 CRL 재전송");
                Batch5BinaryTest.commitList(name, revoked);
                Batch5BinaryTest.witness(name, revoked);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("발급처의 CRL이 대조처보다 오래됐습니다");
                assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
                assertThat(Files.readString(output)).isEqualTo(before);
                Files.copy(Batch5BinaryTest.list(revoked), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining(reason);
                // 아직 만료되지 않은 과거 정상 목록으로 되돌려도 폐기 사실을 지울 수 없습니다.
                Files.copy(Batch5BinaryTest.list(current), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Batch5BinaryTest.witness(name, current);
                Batch5BinaryTest.commitList(name, current);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("과거 CRL 재전송");
                Files.delete(live);
                assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(SecurityException.class)
                        .hasStackTraceContaining("HTTP 503");
                assertThat(Files.readString(output)).isEqualTo(before);
                assertThat(repository.getLastJobExecution("receipts", params).getId()).isEqualTo(failed.getId());
                assertThat(repository.getLastStepExecution(failed.getJobInstance(), "export").getExecutionContext()
                        .getInt("receipts.sequence")).isEqualTo(2);
            } finally {
                Files.copy(Batch5BinaryTest.list(name + "-new"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Batch5BinaryTest.witness(name, name + "-new");
                Batch5BinaryTest.commitList(name, name + "-new");
                if (name.equals("issuer") || name.equals("bridge")) {
                    Batch5BinaryTest.publish(name, name + "-new");
                }
            }
        }
        var resumed = policy.run(job, params);
        assertThat(resumed.getStatus()).as(resumed.getAllFailureExceptions().toString()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        var saved = repository.getLastStepExecution(resumed.getJobInstance(), "export");
        assertThat(saved.getWriteCount()).isEqualTo(2);
        var state = saved.getExecutionContext();
        assertThat(state.getInt("receipts.sequence")).isEqualTo(4);
        assertThat(state.getInt("org.springframework.batch.item.export.cities")).isEqualTo(4);
        assertThat(state.getLong("sales.output.written")).isEqualTo(4);
        assertThat(state.getLong("sales.output.current.count")).isEqualTo(Files.size(output));
        assertThat(state.containsKey("sales.cursor.read.count")).isTrue();
        assertThat(state.containsKey("cities.read.count")).isFalse();
        assertThatThrownBy(() -> policy.run(job, params)).isInstanceOf(JobInstanceAlreadyCompleteException.class);
        assertThat(Files.readAllLines(output)).containsExactly("1:서울", "2:부산", "3:대구", "4:인천");
    }

    private JobParameters parameters(long day) {
        return new JobParametersBuilder().addLong("day", day).addString("region", "서울")
                .addString("request", "new", false).toJobParameters();
    }

    private Job dispatch(boolean interrupt) {
        var step = new StepBuilder("deliver", repository).tasklet((contribution, context) -> {
            var execution = contribution.getStepExecution();
            var checkpoint = execution.getExecutionContext();
            int next = checkpoint.getInt("next", 1);
            long day = execution.getJobParameters().getLong("day");
            jdbc.update("insert into deliveries values (?, ?)", day, next);
            if (interrupt && next == 2) {
                throw new IllegalStateException("두 번째 항목 커밋 전 실패");
            }
            checkpoint.putInt("next", next + 1);
            return next == 2 ? RepeatStatus.FINISHED : RepeatStatus.CONTINUABLE;
        }, transactions).build();
        return new JobBuilder("dispatch", repository).listener(new EgovBatchSummaryListener()).start(step).build();
    }

    @Test
    void resumeStoppedBatch5InstanceWithoutReplayingCommittedWork() throws Exception {
        var params = parameters(1);
        var stopped = repository.getLastJobExecution("dispatch", params);
        assertThat(stopped.getStatus()).isEqualTo(BatchStatus.STOPPED);
        var step = repository.getLastStepExecution(stopped.getJobInstance(), "deliver");
        assertThat(step.getExecutionContext().getInt("next")).isEqualTo(2);
        var resumed = policy.run(dispatch(false), params);
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(resumed.getJobInstanceId()).isEqualTo(stopped.getJobInstanceId());
        assertThat(resumed.getId()).isNotEqualTo(stopped.getId());
        assertThat(repository.getJobExecutions(stopped.getJobInstance())).hasSize(2);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=1 order by item", Integer.class))
                .containsExactly(1, 2);
    }

    @Test
    void rejectCompletedBatch5InstanceWithChangedNonIdentifyingParameter() {
        var params = parameters(2);
        var before = repository.getLastJobExecution("dispatch", params);
        assertThat(before.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThatThrownBy(() -> policy.run(dispatch(false), params))
                .isInstanceOf(JobInstanceAlreadyCompleteException.class);
        assertThat(repository.getJobExecutions(before.getJobInstance())).hasSize(1);
    }

    @Test
    void rollBackFailedBatch6WriteThenRestartAndRejectDuplicate() throws Exception {
        var params = parameters(3);
        var failed = policy.run(dispatch(true), params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=3", Integer.class)).containsExactly(1);
        var resumed = policy.run(dispatch(false), params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThatThrownBy(() -> policy.run(dispatch(false), params))
                .isInstanceOf(JobInstanceAlreadyCompleteException.class);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=3 order by item", Integer.class))
                .containsExactly(1, 2);
    }

    @Test
    void restartIndexedInputAfterRotationReplacementAndRestore(@TempDir Path dir) throws Exception {
        var original = Files.writeString(dir.resolve("sales_NDX_20261230090000.csv"), "1\n2\n3\n");
        Files.writeString(dir.resolve("sales_NDX_20261230093000.txt"), "7\n8\n9\n");
        var params = parameters(9);
        var failed = policy.run(indexedSales(dir, true), params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=9", Integer.class)).containsExactly(1);

        Files.writeString(dir.resolve("sales_NDX_20261231090000.csv"), "4\n5\n6\n");
        Files.writeString(dir.resolve("sales_NDX_20261231093000.csv.bak"), "10\n11\n12\n");
        Path backup = Files.move(original, dir.resolve("original.bak"));
        var missing = policy.run(indexedSales(dir, false), params);
        assertThat(missing.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=9", Integer.class)).containsExactly(1);

        Files.writeString(original, "1\n8\n9\n");
        Files.setLastModifiedTime(original, Files.getLastModifiedTime(backup));
        var replaced = policy.run(indexedSales(dir, false), params);
        assertThat(replaced.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=9", Integer.class)).containsExactly(1);

        Files.move(backup, original, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        var resumed = policy.run(indexedSales(dir, false), params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=9 order by item", Integer.class))
                .containsExactly(1, 2, 3);
        var fresh = policy.run(indexedSales(dir, false), parameters(10));
        assertThat(fresh.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=10 order by item", Integer.class))
                .containsExactly(4, 5, 6);
    }

    private Job indexedSales(Path dir, boolean interrupt) {
        var reader = new EgovIndexFileReader<Integer>();
        reader.setResourceLoader(new DefaultResourceLoader());
        reader.setIndexResource(dir.toUri() + "sales_NDX(0).csv");
        var mapper = new DefaultLineMapper<Integer>();
        mapper.setLineTokenizer(new DelimitedLineTokenizer());
        mapper.setFieldSetMapper(fields -> fields.readInt(0));
        reader.setLineMapper(mapper);
        var step = new StepBuilder("importSales", repository).<Integer, Integer>chunk(1)
                .transactionManager(transactions).reader(reader)
                .writer(chunk -> {
                    for (int item : chunk) {
                        jdbc.update("insert into deliveries values (?, ?)", StepSynchronizationManager.getContext()
                                .getStepExecution().getJobParameters().getLong("day"), item);
                        if (interrupt && item == 2) {
                            throw new IllegalStateException("두 번째 행 커밋 전 실패");
                        }
                    }
                }).build();
        return new JobBuilder("indexedSales", repository).start(step).build();
    }

    @Test
    void restartIndexedOutputInTheSameFile(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("sales_NDX_20261230090000.csv"), "old\n");
        var params = parameters(11);
        var failed = policy.run(indexedExport(dir, true), params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        Path output = dir.resolve("sales_NDX_20261230090001.csv");
        assertThat(output).hasContent("1");

        Path newer = Files.writeString(dir.resolve("sales_NDX_20261231090000.csv"), "7\n8\n9\n");
        Path backup = Files.move(output, dir.resolve("output.bak"));
        var missing = policy.run(indexedExport(dir, false), params);
        assertThat(missing.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(output).doesNotExist();

        Files.move(backup, output);
        var resumed = policy.run(indexedExport(dir, false), params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(Files.readAllLines(output)).containsExactly("1", "2", "3");
        assertThat(Files.readAllLines(newer)).containsExactly("7", "8", "9");

        var fresh = policy.run(indexedExport(dir, false), parameters(12));
        assertThat(fresh.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(Files.readAllLines(dir.resolve("sales_NDX_20261231090001.csv"))).containsExactly("1", "2", "3");
        try (var files = Files.list(dir)) {
            assertThat(files).hasSize(4);
        }
    }

    private Job indexedExport(Path dir, boolean interrupt) {
        var writer = new EgovIndexFileWriter<String>();
        writer.setLineAggregator(new PassThroughLineAggregator<>());
        writer.setIndexResource(dir + "/sales_NDX(+1).csv");
        var step = new StepBuilder("exportSales", repository).<String, String>chunk(1)
                .transactionManager(transactions)
                .reader(new FlatFileItemReader<>(new ByteArrayResource("1\n2\n3\n".getBytes(StandardCharsets.US_ASCII)),
                        new PassThroughLineMapper()))
                .processor(item -> {
                    if (interrupt && item.equals("2")) {
                        throw new IllegalStateException("두 번째 행 처리 중 실패");
                    }
                    return item;
                })
                .writer(writer).build();
        return new JobBuilder("indexedExport", repository).start(step).build();
    }

    public static class Delivery {
        // 두 Step이 행마다 객체를 모두 만든 뒤 나머지 필드를 설정하도록 맞춥니다.
        private static final CyclicBarrier BOTH_CREATED = new CyclicBarrier(2);
        private int day;
        private int item;

        public void setDay(int day) throws Exception {
            this.day = day;
            BOTH_CREATED.await(10, TimeUnit.SECONDS);
        }

        public void setItem(int item) { this.item = item; }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void parallelImportsWithSharedMapperKeepEveryRow() throws Exception {
        var objects = new EgovObjectMapper<Delivery>();
        objects.setType(Delivery.class);
        objects.setNames(new String[] {"day", "item"});
        objects.afterPropertiesSet();
        var mapper = new EgovDefaultLineMapper<Delivery>();
        mapper.setLineTokenizer((EgovLineTokenizer) new EgovDelimitedLineTokenizer());
        mapper.setObjectMapper(objects);
        mapper.afterPropertiesSet();

        try (var executor = new SimpleAsyncTaskExecutor()) {
            var split = new FlowBuilder<SimpleFlow>("imports").split(executor)
                    .add(importFlow("importSeoul", "13,1\n13,2\n13,3\n", mapper),
                            importFlow("importBusan", "13,4\n13,5\n13,6\n", mapper)).build();
            var job = new JobBuilder("sharedMapperImport", repository).start(split).end().build();
            assertThat(policy.run(job, parameters(13)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        }
        assertThat(jdbc.queryForList("select item from deliveries where day_id=13 order by item", Integer.class))
                .containsExactly(1, 2, 3, 4, 5, 6);
    }

    private SimpleFlow importFlow(String name, String rows, EgovDefaultLineMapper<Delivery> mapper) {
        var reader = new FlatFileItemReader<>(new ByteArrayResource(rows.getBytes(StandardCharsets.US_ASCII)), mapper);
        var step = new StepBuilder(name, repository).<Delivery, Delivery>chunk(1)
                .transactionManager(transactions).reader(reader)
                .writer(chunk -> {
                    for (var row : chunk) {
                        jdbc.update("insert into deliveries values (?, ?)", row.day, row.item);
                    }
                }).build();
        return new FlowBuilder<SimpleFlow>(name + "Flow").start(step).build();
    }

    @Test
    void restartQuotedCsvImport() throws Exception {
        var params = parameters(14);
        var labels = new java.util.ArrayList<String>();
        var failed = policy.run(quotedImport(labels, true), params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(labels).containsExactly("서울, 중구");

        var resumed = policy.run(quotedImport(labels, false), params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(labels).containsExactly("서울, 중구", "부산", "대전");
        assertThat(jdbc.queryForList("select item from deliveries where day_id=14 order by item", Integer.class))
                .containsExactly(1, 2, 3);
    }

    @Test
    void restartImportWithDotInDelimiter() throws Exception {
        var labels = new java.util.ArrayList<String>();
        var interrupted = new AtomicBoolean();
        Supplier<Job> sales = () -> {
            var tokenizer = new EgovEscapableDelimitedLineTokenizer("|.");
            var reader = new FlatFileItemReader<>(new ByteArrayResource("1|.A|1\n2|.B|2\n3|.C|3\n".getBytes(StandardCharsets.UTF_8)),
                    (line, number) -> tokenizer.tokenize(line));
            reader.setName("dotSales");
            var step = new StepBuilder("dotSales", repository).<List<String>, List<String>>chunk(1).transactionManager(transactions)
                    .reader(reader).writer(chunk -> {
                        for (var row : chunk) {
                            assertThat(row).hasSize(2);
                            jdbc.update("insert into deliveries values (21, ?)", Integer.valueOf(row.get(0)));
                            if (row.get(0).equals("2") && interrupted.compareAndSet(false, true)) {
                                throw new IllegalStateException("두 번째 행 커밋 전 실패");
                            }
                            labels.add(row.get(1));
                        }
                    }).build();
            return new JobBuilder("dotSales", repository).start(step).build();
        };
        assertThat(policy.run(sales.get(), parameters(21)).getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(labels).containsExactly("A|1");
        assertThat(policy.run(sales.get(), parameters(21)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(labels).containsExactly("A|1", "B|2", "C|3");
        assertThat(jdbc.queryForList("select item from deliveries where day_id=21 order by item", Integer.class)).containsExactly(1, 2, 3);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Job quotedImport(List<String> labels, boolean interrupt) {
        var objects = new EgovObjectMapper<Entry>();
        objects.setType(Entry.class);
        objects.setNames(new String[] {"label", "item"});
        objects.afterPropertiesSet();
        var mapper = new EgovDefaultLineMapper<Entry>();
        mapper.setLineTokenizer((EgovLineTokenizer) new EgovDelimitedLineTokenizer());
        mapper.setObjectMapper(objects);
        mapper.afterPropertiesSet();
        var rows = "\"서울, 중구\",\"1\"\n\"부산\",\"2\"\n\"대전\",\"3\"\n";
        var reader = new FlatFileItemReader<>(new ByteArrayResource(rows.getBytes(StandardCharsets.UTF_8)), mapper);
        reader.setEncoding("UTF-8");
        var step = new StepBuilder("importQuoted", repository).<Entry, Entry>chunk(1)
                .transactionManager(transactions).reader(reader)
                .writer(chunk -> {
                    for (var row : chunk) {
                        jdbc.update("insert into deliveries values (14, ?)", row.getItem());
                        if (interrupt && row.getItem() == 2) {
                            throw new IllegalStateException("두 번째 행 커밋 전 실패");
                        }
                        labels.add(row.getLabel());
                    }
                }).build();
        return new JobBuilder("quotedImport", repository).start(step).build();
    }

    @Test
    void restartByteRecordsWithDifferentInputBoundaries() throws Exception {
        var params = parameters(8);
        var failed = policy.run(byteRecords(2, true), params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        var checkpoint = repository.getLastStepExecution(failed.getJobInstance(), "importBytes").getExecutionContext();
        assertThat(checkpoint.getInt("EgovFlatFileByteReader.read.count")).isEqualTo(1);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=8", Integer.class)).containsExactly(1);

        var resumed = policy.run(byteRecords(1, false), params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=8 order by item", Integer.class))
                .containsExactly(1, 2, 3);
        assertThatThrownBy(() -> policy.run(byteRecords(3, false), params))
                .isInstanceOf(JobInstanceAlreadyCompleteException.class);
    }

    private Job byteRecords(int split, boolean interrupt) {
        byte[] data = "1\r\n2\r\n3".getBytes(StandardCharsets.US_ASCII);
        var reader = new EgovFlatFileByteReader<Integer>();
        reader.setLength(1);
        reader.setResource(new InputStreamResource(new SequenceInputStream(
                new ByteArrayInputStream(data, 0, split), new ByteArrayInputStream(data, split, data.length - split))));
        reader.setLineMapper(new EgovByteLineMapper<>() {
            @Override
            public Integer mapLine(byte[] line, int lineNumber) {
                return Integer.valueOf(new String(line, StandardCharsets.US_ASCII).strip());
            }
        });
        var step = new StepBuilder("importBytes", repository).<Integer, Integer>chunk(1)
                .transactionManager(transactions).reader(reader).writer(chunk -> {
                    for (int item : chunk) {
                        jdbc.update("insert into deliveries values (8, ?)", item);
                        if (interrupt && item == 2) {
                            throw new IllegalStateException("두 번째 행 커밋 전 실패");
                        }
                    }
                }).build();
        return new JobBuilder("byteRecords", repository).start(step).build();
    }

    @Test
    void restartCompositeCursorAfterWriteAndCloseFailures(@Autowired DataSource db) throws Exception {
        String sql = "select n from generate_series(1, 3) as t(n) order by n";
        var first = new JdbcCursorItemReader<Integer>(db, sql, (rs, row) -> rs.getInt(1)) {
            private boolean fail = true;

            @Override
            public void close() {
                super.close();
                if (fail) {
                    fail = false;
                    throw new ItemStreamException("첫 커서 종료 실패");
                }
            }
        };
        var second = new JdbcCursorItemReader<Integer>(db, sql, (rs, row) -> rs.getInt(1));
        first.setName("leftCursor");
        second.setName("rightCursor");
        var reader = new EgovCompositeCursorReader<Integer>();
        reader.setItemReaderList(List.of(first, second));
        reader.setReturnType("DATA");
        reader.setItemsMapper(items -> {
            assertThat(items[0]).isEqualTo(items[1]);
            return (Integer) items[1];
        });

        var failWrite = new AtomicBoolean(true);
        var step = new StepBuilder("copyRows", repository).<Integer, Integer>chunk(1)
                .transactionManager(transactions).reader(reader).writer(chunk -> {
                    for (int item : chunk) {
                        jdbc.update("insert into deliveries values (7, ?)", item);
                        if (item == 2 && failWrite.getAndSet(false)) {
                            throw new IllegalStateException("두 번째 행 커밋 전 실패");
                        }
                    }
                }).build();
        var job = new JobBuilder("copyCursors", repository).start(step).build();
        var params = parameters(7);
        var failed = policy.run(job, params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        var checkpoint = repository.getLastStepExecution(failed.getJobInstance(), "copyRows").getExecutionContext();
        assertThat(checkpoint.getInt("leftCursor.read.count")).isEqualTo(1);
        assertThat(checkpoint.getInt("rightCursor.read.count")).isEqualTo(1);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=7", Integer.class)).containsExactly(1);

        var resumed = policy.run(job, params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=7 order by item", Integer.class))
                .containsExactly(1, 2, 3);
    }

    @Test
    void runnerKeepsInstanceWhenOnlyTheOperatorChanges(@Autowired ApplicationContext context) throws Exception {
        var interrupted = new AtomicBoolean();
        var job = new JobBuilder("runnerSales", repository).start(new StepBuilder("sales", repository).tasklet((contribution, chunk) -> {
            var checkpoint = contribution.getStepExecution().getExecutionContext();
            int next = checkpoint.getInt("next", 1);
            jdbc.update("insert into deliveries values (?, ?)",
                    Long.valueOf(contribution.getStepExecution().getJobParameters().getString("day")), next);
            if (next == 2 && interrupted.compareAndSet(false, true)) {
                throw new IllegalStateException("두 번째 항목 커밋 전 실패");
            }
            checkpoint.putInt("next", next + 1);
            return next == 2 ? RepeatStatus.FINISHED : RepeatStatus.CONTINUABLE;
        }, transactions).build()).build();
        var registry = new MapJobRegistry();
        registry.register(job);
        var factory = new JobOperatorFactoryBean();
        factory.setApplicationContext(context);
        factory.setJobRepository(repository);
        factory.setTransactionManager(transactions);
        factory.setJobRegistry(registry);
        factory.afterPropertiesSet();
        var runner = new EgovBatchRunner((JobOperator) factory.getObject(), repository, repository);

        Long failed = runner.start("runnerSales", runner.convertJobParametersToString(salesParameters("kim")));
        assertThat(runner.getJobExecution(failed).getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThatThrownBy(() -> runner.start("runnerSales", runner.convertJobParametersToString(salesParameters("lee"))))
                .isInstanceOf(JobInstanceAlreadyExistsException.class);

        var resumed = runner.getJobExecution(runner.restart(failed));
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(resumed.getJobParameters().getString("operator")).isEqualTo("kim");
        assertThatThrownBy(() -> runner.start("runnerSales", runner.convertJobParametersToString(salesParameters("lee"))))
                .isInstanceOf(JobInstanceAlreadyExistsException.class);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=20 order by item", Integer.class)).containsExactly(1, 2);
    }

    private static JobParameters salesParameters(String operator) {
        return new JobParametersBuilder().addLong("day", 20L).addString("operator", operator, false).toJobParameters();
    }

    public static class Registration {
        private String registrant;

        public String getRegistrant() { return registrant; }
        public void setRegistrant(String registrant) { this.registrant = registrant; }
    }

    public static class Sale extends Registration {
        private int id;

        public int getId() { return id; }
        public void setId(int id) { this.id = id; }
    }

    @Test
    void restartImportWithInheritedFields(@Autowired DataSource db) throws Exception {
        jdbc.execute("create table inherited_sales(id int primary key, registrant varchar(20) not null)");
        try {
            var interrupted = new AtomicBoolean();
            Supplier<Job> sales = () -> {
                var objects = new EgovObjectMapper<Sale>();
                objects.setType(Sale.class);
                objects.setNames(new String[] {"registrant", "id"});
                objects.afterPropertiesSet();
                var lines = new EgovDefaultLineMapper<Sale>();
                lines.setLineTokenizer((EgovLineTokenizer) new EgovDelimitedLineTokenizer());
                lines.setObjectMapper(objects);
                var reader = new FlatFileItemReader<>(new ByteArrayResource("kim,1\nlee,2\npark,3\n".getBytes(StandardCharsets.UTF_8)), lines);
                reader.setName("sales");
                var writer = new EgovJdbcBatchItemWriter<Sale>();
                writer.setDataSource(db);
                writer.setSql("insert into inherited_sales values (?, ?)");
                writer.setParams(new String[] {"id", "registrant"});
                writer.setItemPreparedStatementSetter(new EgovMethodMapItemPreparedStatementSetter<>());
                writer.afterPropertiesSet();
                var step = new StepBuilder("sales", repository).<Sale, Sale>chunk(1).transactionManager(transactions)
                        .reader(reader).processor(sale -> {
                            if (sale.getId() == 2 && interrupted.compareAndSet(false, true)) {
                                throw new IllegalStateException("두 번째 행 처리 중 실패");
                            }
                            return sale;
                        }).writer(writer).build();
                return new JobBuilder("inheritedSales", repository).start(step).build();
            };
            assertThat(policy.run(sales.get(), parameters(19)).getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(jdbc.queryForList("select registrant from inherited_sales order by id", String.class)).containsExactly("kim");
            assertThat(policy.run(sales.get(), parameters(19)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(jdbc.queryForList("select registrant from inherited_sales order by id", String.class)).containsExactly("kim", "lee", "park");
        } finally {
            jdbc.execute("drop table inherited_sales");
        }
    }

    public record Receipt(Integer id, Long amount, Boolean paid, java.util.Date receivedAt, LocalDate dueDate) {
        public Integer getId() { return id; }
        public Long getAmount() { return amount; }
        public Boolean getPaid() { return paid; }
        public java.util.Date getReceivedAt() { return receivedAt; }
        public LocalDate getDueDate() { return dueDate; }
    }

    @Test
    void restartJdbcWriterWithNullableFields(@Autowired DataSource db) throws Exception {
        jdbc.execute("create table receipts(id int primary key, amount bigint, paid boolean, received_at timestamp, due_date date)");
        try {
            var writer = new EgovJdbcBatchItemWriter<Receipt>();
            writer.setDataSource(db);
            writer.setSql("insert into receipts values (?, ?, ?, ?, ?)");
            writer.setParams(new String[] {"id", "amount", "paid", "receivedAt", "dueDate"});
            writer.setItemPreparedStatementSetter(new EgovMethodMapItemPreparedStatementSetter<>());
            writer.afterPropertiesSet();
            var received = Timestamp.valueOf("2026-12-31 10:20:30.123");
            var interrupted = new AtomicBoolean();
            Supplier<Job> receipts = () -> {
                var reader = new FlatFileItemReader<>(new ByteArrayResource("1\n2\n3\n".getBytes(StandardCharsets.UTF_8)), new PassThroughLineMapper());
                reader.setName("receipts");
                var step = new StepBuilder("receipts", repository).<String, Receipt>chunk(1).transactionManager(transactions)
                        .reader(reader).processor(line -> {
                            int id = Integer.parseInt(line);
                            if (id == 3 && interrupted.compareAndSet(false, true)) {
                                throw new IllegalStateException("세 번째 행 처리 중 실패");
                            }
                            return id == 2 ? new Receipt(id, null, null, null, null)
                                    : new Receipt(id, id * 3_000_000_000L, true, new java.util.Date(received.getTime()), LocalDate.of(2026, 12, 31));
                        }).writer(writer).build();
                return new JobBuilder("receipts", repository).start(step).build();
            };
            assertThat(policy.run(receipts.get(), parameters(18)).getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(jdbc.queryForList("select id from receipts order by id", Integer.class)).containsExactly(1, 2);
            assertThat(policy.run(receipts.get(), parameters(18)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(jdbc.queryForList("select amount from receipts order by id", Long.class)).containsExactly(3_000_000_000L, null, 9_000_000_000L);
            assertThat(jdbc.queryForList("select paid from receipts order by id", Boolean.class)).containsExactly(true, null, true);
            assertThat(jdbc.queryForList("select received_at from receipts order by id", Timestamp.class)).containsExactly(received, null, received);
            assertThat(jdbc.queryForList("select due_date from receipts order by id", java.sql.Date.class))
                    .containsExactly(java.sql.Date.valueOf("2026-12-31"), null, java.sql.Date.valueOf("2026-12-31"));
        } finally {
            jdbc.execute("drop table receipts");
        }
    }

    interface SalesMapper {
        @Insert("insert into sales(id, batch_id, org) values (#{id}, #{batchId,jdbcType=VARCHAR}, #{org,jdbcType=VARCHAR})")
        void add(Map<String, Object> parameters);
    }

    @Test
    void parallelMyBatisWritersKeepSharedVariables(@Autowired DataSource db) throws Exception {
        jdbc.execute("create table sales(id int primary key, batch_id varchar(20), org varchar(20))");
        var configuration = new Configuration(new Environment("sales", new SpringManagedTransactionFactory(), db));
        configuration.addMapper(SalesMapper.class);
        var sessions = new SqlSessionFactoryBuilder().build(configuration);
        var jobVariables = new EgovJobVariableListener();
        jobVariables.setPros(variable("batchId", "B-2026"));
        var stepVariables = new EgovStepVariableListener();
        stepVariables.setPros(variable("org", "SEOUL"));
        try (var executor = new SimpleAsyncTaskExecutor()) {
            var flows = IntStream.range(0, 4).mapToObj(n -> {
                var writer = new EgovMyBatisBatchItemWriter<Map<String, Object>>();
                writer.setSqlSessionFactory(sessions);
                writer.setStatementId(SalesMapper.class.getName() + ".add");
                writer.setJobVariable(jobVariables);
                writer.setStepVariable(stepVariables);
                var rows = IntStream.range(n * 5000, (n + 1) * 5000).mapToObj(id -> Map.<String, Object>of("id", id)).toList();
                var step = new StepBuilder("sales" + n, repository).<Map<String, Object>, Map<String, Object>>chunk(500)
                        .transactionManager(transactions).reader(new ListItemReader<>(rows)).writer(writer)
                        .listener(stepVariables).build();
                return new FlowBuilder<SimpleFlow>("sales" + n).start(step).build();
            }).toArray(SimpleFlow[]::new);
            var job = new JobBuilder("sales", repository).listener(jobVariables)
                    .start(new FlowBuilder<SimpleFlow>("parallel").split(executor).add(flows).build()).end().build();
            assertThat(policy.run(job, parameters(17)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(jdbc.queryForObject("select count(*) from sales where batch_id='B-2026' and org='SEOUL'", Integer.class))
                    .isEqualTo(20000);
        } finally {
            jdbc.execute("drop table sales");
        }
    }

    private static Properties variable(String name, String value) {
        var properties = new Properties();
        properties.setProperty(name, value);
        return properties;
    }

    @Test
    void restartShellStepAfterFailureWithLargeErrorOutput(@TempDir Path dir) throws Exception {
        var script = dir.resolve("export.sh");
        Files.writeString(script, "i=0\nwhile [ $i -lt 256 ]; do printf '%01023d\\n' $i >&2; i=$((i+1)); done\nexit 1\n");
        var shell = new TaskletShellStep();
        shell.setShellScript("sh " + script);
        shell.setEncoding("UTF-8");
        var record = new StepBuilder("record", repository).tasklet((contribution, context) -> {
            jdbc.update("insert into deliveries values (16, 1)");
            return RepeatStatus.FINISHED;
        }, transactions).build();
        var job = new JobBuilder("shellExport", repository).start(record)
                .next(new StepBuilder("shell", repository).tasklet(shell, transactions).build()).build();
        var params = parameters(16);
        var failed = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> policy.run(job, params));
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);

        Files.writeString(script, "exit 0\n");
        var resumed = policy.run(job, params);
        assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForList("select item from deliveries where day_id=16", Integer.class)).containsExactly(1);
    }

    @Test
    void concurrentRestartRunsOnOneServerOnly(@Autowired DataSource db, @Autowired JobOperator operator) throws Exception {
        jdbc.execute("create table launch_lock (resource_id varchar(200) primary key, "
                + "owner_id varchar(200) not null, acquired_time timestamp not null)");
        var params = parameters(15);
        var failed = policy.run(dispatch(true), params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);

        // 두 서버가 모두 거부되거나 실행 중 조회를 통과한 뒤에 실행을 등록합니다.
        var decided = new CountDownLatch(2);
        Callable<Object> restart = () -> {
            var server = new EgovJobExecutionPolicyLauncher((job, parameters) -> {
                decided.countDown();
                try {
                    assertThat(decided.await(15, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return operator.run(job, parameters);
            }, repository);
            server.setLaunchLock(new EgovJdbcResourceLock(db, "launch_lock"));
            try {
                return server.run(dispatch(false), params).getStatus();
            } catch (JobExecutionAlreadyRunningException e) {
                decided.countDown();
                return "rejected";
            }
        };
        var servers = Executors.newFixedThreadPool(2);
        try {
            var first = servers.submit(restart);
            var second = servers.submit(restart);
            assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(BatchStatus.COMPLETED, "rejected");
            assertThat(repository.getJobExecutions(failed.getJobInstance())).hasSize(2);
            assertThat(jdbc.queryForList("select item from deliveries where day_id=15 order by item", Integer.class))
                    .containsExactly(1, 2);
            assertThat(jdbc.queryForObject("select count(*) from launch_lock", Integer.class)).isZero();
        } finally {
            servers.shutdownNow();
            jdbc.execute("drop table launch_lock");
        }
    }

    @Test
    void restartOnlyTheStepDeniedTheSharedResource(@Autowired DataSource db) throws Exception {
        jdbc.execute("create table step_resource_lock (resource_id varchar(200) primary key, "
                + "owner_id varchar(200) not null, acquired_time timestamp not null)");
        var lock = new EgovJdbcResourceLock(db, "step_resource_lock");
        var attempts = new CountDownLatch(2);
        var listener = new EgovResourceLockStepListener(lock, "deliveries") {
            @Override
            public void beforeStep(StepExecution execution) {
                try {
                    super.beforeStep(execution);
                } finally {
                    attempts.countDown();
                }
            }
        };

        try (var executor = new SimpleAsyncTaskExecutor()) {
            var split = new FlowBuilder<SimpleFlow>("exports").split(executor)
                    .add(exportFlow(1, listener, attempts), exportFlow(2, listener, attempts)).build();
            var job = new JobBuilder("sharedExport", repository).start(split).build().build();
            var params = parameters(6);
            var failed = policy.run(job, params);
            assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(failed.getAllFailureExceptions()).anyMatch(EgovResourceLockException.class::isInstance);
            assertThat(jdbc.queryForList("select item from deliveries where day_id=6", Integer.class)).hasSize(1);
            assertThat(lock.isLocked("deliveries")).isFalse();

            var resumed = policy.run(job, params);
            assertThat(resumed.getJobInstanceId()).isEqualTo(failed.getJobInstanceId());
            assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(jdbc.queryForList("select item from deliveries where day_id=6 order by item", Integer.class))
                    .containsExactly(1, 2);
            assertThat(lock.isLocked("deliveries")).isFalse();
        } finally {
            jdbc.execute("drop table step_resource_lock");
        }
    }

    private SimpleFlow exportFlow(int item, StepExecutionListener listener, CountDownLatch attempts) {
        var step = new StepBuilder("export" + item, repository).tasklet((contribution, context) -> {
            // 먼저 진입한 Step이 두 번째 획득 시도 전에 락을 해제하지 않도록 기다립니다.
            assertThat(attempts.await(15, TimeUnit.SECONDS)).isTrue();
            jdbc.update("insert into deliveries values (6, ?)", item);
            return RepeatStatus.FINISHED;
        }, transactions).listener(listener).build();
        return new FlowBuilder<SimpleFlow>("flow" + item).start(step).build();
    }

    @Test
    void rejectDifferentParametersWhileSameJobNameIsRunning() throws Exception {
        var step = new StepBuilder("policy", repository).tasklet((contribution, context) -> {
            assertThatThrownBy(() -> policy.run(dispatch(false), parameters(5)))
                    .isInstanceOf(JobExecutionAlreadyRunningException.class);
            return RepeatStatus.FINISHED;
        }, transactions).build();
        var running = new JobBuilder("dispatch", repository).start(step).build();
        assertThat(policy.run(running, parameters(4)).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(repository.getJobInstance("dispatch", parameters(5))).isNull();
    }
}
