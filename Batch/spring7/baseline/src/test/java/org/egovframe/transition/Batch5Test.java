package org.egovframe.transition;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobInterruptedException;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobLauncher;
import org.springframework.batch.core.repository.support.JobRepositoryFactoryBean;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Batch5Test {
    @Test
    void leaveOneStoppedAndOneCompletedInstance() throws Exception {
        var db = new DriverManagerDataSource(System.getenv("SPRING_DATASOURCE_URL"),
                System.getenv("PGUSER"), System.getenv("PGPASSWORD"));
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql"))
                .execute(db);
        var jdbc = new JdbcTemplate(db);
        jdbc.execute("create table deliveries (day_id bigint, item integer, primary key(day_id, item))");
        var tx = new DataSourceTransactionManager(db);
        var factory = new JobRepositoryFactoryBean();
        factory.setDataSource(db);
        factory.setTransactionManager(tx);
        factory.afterPropertiesSet();
        var repository = factory.getObject();
        var launcher = new TaskExecutorJobLauncher();
        launcher.setJobRepository(repository);
        launcher.afterPropertiesSet();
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
