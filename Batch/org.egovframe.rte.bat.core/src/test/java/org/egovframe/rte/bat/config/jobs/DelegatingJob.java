package org.egovframe.rte.bat.config.jobs;

import org.egovframe.rte.bat.config.BatchTestConfig;
import org.egovframe.rte.bat.config.SyncJobLauncherConfig;
import org.egovframe.rte.bat.sample.domain.person.PersonService;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemReader;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.adapter.ItemReaderAdapter;
import org.springframework.batch.infrastructure.item.adapter.PropertyExtractingDelegatingItemWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * ItemReaderAdapter 및 PropertyExtractingDelegatingItemWriter를 사용해 외부 Bean(PersonService)의 메서드를 호출
 */
@Configuration
@Import({BatchTestConfig.class, SyncJobLauncherConfig.class})
public class DelegatingJob {

    @Bean
    public PersonService personService() {
        return new PersonService();
    }

    /**
     * Reader Adapter : personService.getData()를 호출하여 데이터를 읽음
     */
    @Bean
    public ItemReader<Object> readerAdapter(PersonService personService) {
        ItemReaderAdapter<Object> adapter = new ItemReaderAdapter<>();
        adapter.setTargetObject(personService);
        adapter.setTargetMethod("getData");
        return adapter;
    }

    /**
     * Writer Adapter : firstName 및 address.city 값을 processPerson() 호출에 인자로 전달
     */
    @Bean
    public ItemWriter<Object> propertyExtractingDelegatingItemWriter(PersonService personService) {
        PropertyExtractingDelegatingItemWriter<Object> writer = new PropertyExtractingDelegatingItemWriter<>();
        writer.setTargetObject(personService);
        writer.setTargetMethod("processPerson");
        writer.setFieldsUsedAsTargetMethodArguments(new String[]{"firstName", "address.city"});
        return writer;
    }

    @Bean
    public Step delegateStep1(PersonService personService, JobRepository jobRepository, PlatformTransactionManager transactionManager) {
        return new StepBuilder("delegateStep1", jobRepository)
                .chunk(3)
                .transactionManager(transactionManager)
                .reader(readerAdapter(personService))
                .writer(propertyExtractingDelegatingItemWriter(personService))
                .build();
    }

    @Bean
    public Job delegateJob(PersonService personService, JobRepository jobRepository, PlatformTransactionManager transactionManager) {
        return new JobBuilder("testJobGroup.delegateJob", jobRepository)
                .start(delegateStep1(personService, jobRepository, transactionManager))
                .build();
    }

}
