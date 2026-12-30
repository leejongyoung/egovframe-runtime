package org.egovframe.rte.bat.config;

import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.support.JobOperatorFactoryBean;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.test.JobLauncherTestUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
public class SimpleJobLauncherConfig {

    @Bean
    public JobRegistry jobRegistry() {
        return new MapJobRegistry();
    }

    @Bean({"jobOperator", "jobLauncher"})
    public JobOperatorFactoryBean jobOperator(JobRepository jobRepository, JobRegistry jobRegistry,
                                              PlatformTransactionManager transactionManager,
                                              @Qualifier("jobLauncherTaskExecutor") ObjectProvider<TaskExecutor> executor) {
        JobOperatorFactoryBean factory = new JobOperatorFactoryBean();
        factory.setJobRepository(jobRepository);
        factory.setJobRegistry(jobRegistry);
        factory.setTransactionManager(transactionManager);
        executor.ifAvailable(factory::setTaskExecutor);
        return factory;
    }

    @Bean
    public JobLauncherTestUtils jobLauncherTestUtils(JobOperator jobOperator, JobRepository jobRepository,
                                                     ObjectProvider<Job> jobs) {
        JobLauncherTestUtils testUtils = new JobLauncherTestUtils();
        testUtils.setJobLauncher(jobOperator);
        testUtils.setJobRepository(jobRepository);
        jobs.ifUnique(testUtils::setJob);
        return testUtils;
    }

}
