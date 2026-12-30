package org.egovframe.rte.bat.config.jobs;

import org.egovframe.rte.bat.config.BatchTestConfig;
import org.egovframe.rte.bat.sample.domain.trade.CustomerCredit;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.partition.support.MultiResourcePartitioner;
import org.springframework.batch.core.partition.Partitioner;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.MultiResourceItemReader;
import org.springframework.batch.infrastructure.item.file.mapping.BeanWrapperFieldSetMapper;
import org.springframework.batch.infrastructure.item.file.mapping.DefaultLineMapper;
import org.springframework.batch.infrastructure.item.file.transform.BeanWrapperFieldExtractor;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineAggregator;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineTokenizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Scope;
import org.springframework.context.annotation.ScopedProxyMode;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;

/**
 * 파일 기반 파티셔닝(partitioning) 기능을 이용해 여러 CSV 파일을 병렬로 처리하는 배치 작업
 */
@Configuration
@Import(BatchTestConfig.class)
public class PartitionFileJob {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Bean
    public Partitioner partitioner() throws IOException {
        MultiResourcePartitioner partitioner = new MultiResourcePartitioner();
        partitioner.setResources(new PathMatchingResourcePatternResolver()
                .getResources("classpath:META-INF/spring/delimited*.csv"));
        return partitioner;
    }

    @Bean
    public Step slaveStep() {
        return new StepBuilder("step1", jobRepository)
                .<CustomerCredit, CustomerCredit>chunk(5)
                .transactionManager(transactionManager)
                .reader(itemReader(null))
                .writer(itemWriter(null))
                .listener(fileNameListener())
                .build();
    }

    @Bean
    public Step partitionStep() throws IOException {
        return new StepBuilder("step", jobRepository)
                .partitioner("step1", partitioner())
                .step(slaveStep())
                .taskExecutor(taskExecutor())
                .gridSize(4)
                .build();
    }

    @Bean
    public Job partitionJob() throws IOException {
        return new JobBuilder("partitionJob", jobRepository)
                .start(partitionStep())
                .build();
    }

    @Bean
    public TaskExecutor taskExecutor() {
        return new SimpleAsyncTaskExecutor("partition_executor");
    }

    @Bean
    @StepScope
    public FlatFileItemReader<CustomerCredit> itemReader(
            @Value("#{stepExecutionContext['fileName']}") Resource fileName) {
        DelimitedLineTokenizer tokenizer = new DelimitedLineTokenizer();
        tokenizer.setNames("name", "credit");

        BeanWrapperFieldSetMapper<CustomerCredit> fieldSetMapper = new BeanWrapperFieldSetMapper<>();
        fieldSetMapper.setTargetType(CustomerCredit.class);

        DefaultLineMapper<CustomerCredit> lineMapper = new DefaultLineMapper<>();
        lineMapper.setLineTokenizer(tokenizer);
        lineMapper.setFieldSetMapper(fieldSetMapper);

        return new FlatFileItemReader<>(fileName, lineMapper);
    }

    @Bean
    @StepScope
    public FlatFileItemWriter<CustomerCredit> itemWriter(
            @Value("#{stepExecutionContext['fileName']}") String fileName) {
        // fileName에서 파일명 추출하여 유니크한 출력 파일명 생성
        String baseFileName = "partition";
        if (fileName != null) {
            // fileName에서 실제 파일명 부분만 추출
            String[] parts = fileName.split("/");
            String actualFileName = parts[parts.length - 1];
            if (actualFileName.contains(".")) {
                baseFileName = actualFileName.substring(0, actualFileName.lastIndexOf("."));
            }
        }

        DelimitedLineAggregator<CustomerCredit> aggregator = new DelimitedLineAggregator<>();
        aggregator.setDelimiter(",");

        BeanWrapperFieldExtractor<CustomerCredit> extractor = new BeanWrapperFieldExtractor<>("name", "credit");
        aggregator.setFieldExtractor(extractor);

        return new FlatFileItemWriter<>(new FileSystemResource("./target/test-outputs/partition/file/" + baseFileName + "_output.csv"), aggregator);
    }

    @Bean
    @StepScope
    public StepExecutionListener fileNameListener() {
        return new StepExecutionListener() {
            @Override
            public void beforeStep(StepExecution stepExecution) {
                ExecutionContext executionContext = stepExecution.getExecutionContext();
                String inputName = stepExecution.getStepName().replace(":", "-");
                if (executionContext.containsKey("fileName")) {
                    String fileName = executionContext.getString("fileName");
                    // fileName에서 실제 파일명 부분만 추출
                    String[] parts = fileName.split("/");
                    String actualFileName = parts[parts.length - 1];
                    if (actualFileName.contains(".")) {
                        inputName = actualFileName.substring(0, actualFileName.lastIndexOf("."));
                    }
                }
                if (!executionContext.containsKey("outputFile")) {
                    executionContext.putString("outputFile", "./target/test-outputs/partition/file/" + inputName + "_output.csv");
                }
            }
        };
    }

    /**
     * 테스트에서 입력 데이터를 읽기 위한 Reader (모든 입력 파일 읽기용)
     */
    @Bean
    public MultiResourceItemReader<CustomerCredit> inputReader() throws IOException {
        DelimitedLineTokenizer tokenizer = new DelimitedLineTokenizer();
        tokenizer.setDelimiter(",");
        tokenizer.setNames("name", "credit");

        BeanWrapperFieldSetMapper<CustomerCredit> mapper = new BeanWrapperFieldSetMapper<>();
        mapper.setTargetType(CustomerCredit.class);

        DefaultLineMapper<CustomerCredit> lineMapper = new DefaultLineMapper<>();
        lineMapper.setLineTokenizer(tokenizer);
        lineMapper.setFieldSetMapper(mapper);

        FlatFileItemReader<CustomerCredit> delegate = new FlatFileItemReader<>(lineMapper);

        MultiResourceItemReader<CustomerCredit> reader = new MultiResourceItemReader<>(delegate);
        reader.setResources(new PathMatchingResourcePatternResolver()
                .getResources("classpath:META-INF/spring/delimited*.csv"));

        // MultiResourceItemReader가 제대로 동작하도록 설정
        reader.setStrict(false);

        return reader;
    }

    /**
     * 테스트에서 출력 파일을 읽기 위한 Reader
     */
    @Bean
    @Scope(value = "prototype", proxyMode = ScopedProxyMode.NO)
    public MultiResourceItemReader<CustomerCredit> outputTestReader() throws IOException {
        DelimitedLineTokenizer tokenizer = new DelimitedLineTokenizer();
        tokenizer.setDelimiter(",");
        tokenizer.setNames("name", "credit");

        BeanWrapperFieldSetMapper<CustomerCredit> mapper = new BeanWrapperFieldSetMapper<>();
        mapper.setTargetType(CustomerCredit.class);

        DefaultLineMapper<CustomerCredit> lineMapper = new DefaultLineMapper<>();
        lineMapper.setLineTokenizer(tokenizer);
        lineMapper.setFieldSetMapper(mapper);

        FlatFileItemReader<CustomerCredit> delegate = new FlatFileItemReader<>(lineMapper);
        delegate.setStrict(false); // 파일이 없어도 오류가 발생하지 않도록 설정

        MultiResourceItemReader<CustomerCredit> reader = new MultiResourceItemReader<>(delegate);

        reader.setResources(new PathMatchingResourcePatternResolver()
                .getResources("file:./target/test-outputs/partition/file/*_output.csv"));

        // MultiResourceItemReader가 제대로 동작하도록 설정
        reader.setStrict(false);

        return reader;
    }

}
