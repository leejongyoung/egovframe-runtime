package org.egovframe.rte.bat.config.jobs;

import org.egovframe.rte.bat.config.BatchTestConfig;
import org.egovframe.rte.bat.sample.domain.trade.CustomerCredit;
import org.egovframe.rte.bat.sample.domain.trade.CustomerCreditIncreaseProcessor;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.mapping.BeanWrapperFieldSetMapper;
import org.springframework.batch.infrastructure.item.file.mapping.DefaultLineMapper;
import org.springframework.batch.infrastructure.item.file.transform.BeanWrapperFieldExtractor;
import org.springframework.batch.infrastructure.item.file.transform.FixedLengthTokenizer;
import org.springframework.batch.infrastructure.item.file.transform.FormatterLineAggregator;
import org.springframework.batch.infrastructure.item.file.transform.Range;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;

/**
 * 고정 길이(고정 폭) 포맷의 파일을 읽고 처리한 후 동일한 고정 길이 포맷으로 출력하는 배치 작업
 */
@Configuration
@Import(BatchTestConfig.class)
public class FixedLengthIoJob {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Bean
    @StepScope
    public FlatFileItemReader<CustomerCredit> itemReader(
            @Value("#{jobParameters['inputFile']}") String inputFile) {
        // 출력 파일을 다시 읽는 경우 (pointReaderToOutput)는 FileSystemResource 사용
        Resource input = inputFile != null && (inputFile.startsWith("./target/test-outputs/") || Path.of(inputFile).isAbsolute())
                ? new FileSystemResource(inputFile) : new ClassPathResource(inputFile);

        FixedLengthTokenizer tokenizer = new FixedLengthTokenizer(new Range(1, 9), new Range(10, 11));
        tokenizer.setNames("name", "credit");

        BeanWrapperFieldSetMapper<CustomerCredit> fieldSetMapper = new BeanWrapperFieldSetMapper<>();
        fieldSetMapper.setTargetType(CustomerCredit.class);

        DefaultLineMapper<CustomerCredit> lineMapper = new DefaultLineMapper<>();
        lineMapper.setLineTokenizer(tokenizer);
        lineMapper.setFieldSetMapper(fieldSetMapper);

        return new FlatFileItemReader<>(input, lineMapper);
    }

    @Bean
    public ItemProcessor<CustomerCredit, CustomerCredit> itemProcessor() {
        return new CustomerCreditIncreaseProcessor();
    }

    @Bean
    @StepScope
    public FlatFileItemWriter<CustomerCredit> itemWriter(
            @Value("#{jobParameters['outputFile']}") String outputFile) {
        FormatterLineAggregator<CustomerCredit> aggregator = new FormatterLineAggregator<>("%-9s%-2.0f");

        BeanWrapperFieldExtractor<CustomerCredit> extractor = new BeanWrapperFieldExtractor<>("name", "credit");

        aggregator.setFieldExtractor(extractor);

        return new FlatFileItemWriter<>(new FileSystemResource(outputFile), aggregator);
    }

    @Bean
    public Step fixedLengthStep() {
        return new StepBuilder("fixedLengthIostep1", jobRepository)
                .<CustomerCredit, CustomerCredit>chunk(2)
                .transactionManager(transactionManager)
                .reader(itemReader(null))
                .processor(itemProcessor())
                .writer(itemWriter(null))
                .build();
    }

    @Bean
    public Job fixedLengthIoJobBean() {
        return new JobBuilder("fixedLengthIoJob", jobRepository)
                .start(fixedLengthStep())
                .build();
    }

}
