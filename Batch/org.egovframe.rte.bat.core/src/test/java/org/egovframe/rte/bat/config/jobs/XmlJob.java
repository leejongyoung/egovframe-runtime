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
import org.springframework.batch.infrastructure.item.file.mapping.DefaultLineMapper;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineAggregator;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineTokenizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.nio.file.Path;

/**
 * XML 파일을 읽고, 처리한 후, 다시 XML로 출력하는 배치 작업
 */
@Configuration
@Import(BatchTestConfig.class)
public class XmlJob {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Bean
    public Step xmlStep1() {
        return new StepBuilder("xmlStep1", jobRepository)
                .<CustomerCredit, CustomerCredit>chunk(2)
                .transactionManager(transactionManager)
                .reader(itemReader(null))
                .processor(itemProcessor())
                .writer(itemWriter())
                .build();
    }

    @Bean
    public Job xmlJobBean() {
        return new JobBuilder("xmlJob", jobRepository)
                .start(xmlStep1())
                .build();
    }

    @Bean
    @StepScope
    public FlatFileItemReader<CustomerCredit> itemReader(
            @Value("#{jobParameters['inputFile']}") String inputFile) {
        // 출력 파일을 다시 읽는 경우는 FileSystemResource, 일반적인 경우는 ClassPathResource
        Resource input = inputFile != null && (inputFile.startsWith("./target/test-outputs/") || Path.of(inputFile).isAbsolute())
                ? new FileSystemResource(inputFile) : new ClassPathResource(inputFile);

        DelimitedLineTokenizer tokenizer = new DelimitedLineTokenizer();
        tokenizer.setNames("id", "name", "credit");
        tokenizer.setDelimiter(",");

        DefaultLineMapper<CustomerCredit> lineMapper = new DefaultLineMapper<>();
        lineMapper.setLineTokenizer(tokenizer);
        lineMapper.setFieldSetMapper(fieldSet -> {
            CustomerCredit customer = new CustomerCredit();
            customer.setId(fieldSet.readInt("id"));
            customer.setName(fieldSet.readString("name"));
            customer.setCredit(new BigDecimal(fieldSet.readString("credit")));
            return customer;
        });

        return new FlatFileItemReader<>(input, lineMapper);
    }

    @Bean
    public ItemProcessor<CustomerCredit, CustomerCredit> itemProcessor() {
        return new CustomerCreditIncreaseProcessor();
    }

    @Bean
    public FlatFileItemWriter<CustomerCredit> itemWriter() {
        DelimitedLineAggregator<CustomerCredit> aggregator = new DelimitedLineAggregator<>();
        aggregator.setDelimiter(",");
        aggregator.setFieldExtractor(item -> new Object[]{
                item.getId(),
                item.getName(),
                item.getCredit()
        });

        FlatFileItemWriter<CustomerCredit> writer = new FlatFileItemWriter<>(new FileSystemResource("target/test-outputs/output.csv"), aggregator);
        writer.setShouldDeleteIfExists(true);
        return writer;
    }
}
