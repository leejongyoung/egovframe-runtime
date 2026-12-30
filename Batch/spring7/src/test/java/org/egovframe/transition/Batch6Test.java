package org.egovframe.transition;

import javax.sql.DataSource;

import org.egovframe.rte.bat.core.operation.EgovBatchSummaryListener;
import org.egovframe.rte.bat.core.operation.EgovJobExecutionPolicyLauncher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.SpringVersion;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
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
        public void setItem(int item) { this.item = item; }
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
