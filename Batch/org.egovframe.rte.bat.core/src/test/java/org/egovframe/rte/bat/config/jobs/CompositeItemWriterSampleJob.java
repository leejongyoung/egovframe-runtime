package org.egovframe.rte.bat.config.jobs;

import org.egovframe.rte.bat.config.BatchTestConfig;
import org.egovframe.rte.bat.sample.domain.trade.JdbcTradeDao;
import org.egovframe.rte.bat.sample.domain.trade.Trade;
import org.egovframe.rte.bat.sample.domain.trade.TradeFieldSetMapper;
import org.egovframe.rte.bat.sample.domain.trade.TradeWriter;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.mapping.DefaultLineMapper;
import org.springframework.batch.infrastructure.item.file.transform.FixedLengthTokenizer;
import org.springframework.batch.infrastructure.item.file.transform.PassThroughLineAggregator;
import org.springframework.batch.infrastructure.item.file.transform.Range;
import org.springframework.batch.infrastructure.item.support.CompositeItemWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.support.incrementer.DataFieldMaxValueIncrementer;
import org.springframework.jdbc.support.incrementer.HsqlMaxValueIncrementer;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

/**
 * CompositeItemWriter를 활용하여 하나의 ItemWriter에서 여러 대상(DAO, 파일 등)으로 동시에 데이터를 출력
 */
@Configuration
@Import(BatchTestConfig.class)
public class CompositeItemWriterSampleJob {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Bean
    public FixedLengthTokenizer fixedFileTokenizer() {
        FixedLengthTokenizer tokenizer = new FixedLengthTokenizer(new Range(1, 12), new Range(13, 15), new Range(16, 20), new Range(21, 29));
        tokenizer.setNames("ISIN", "Quantity", "Price", "Customer");
        return tokenizer;
    }

    @Bean
    public TradeFieldSetMapper fieldSetMapper() {
        return new TradeFieldSetMapper();
    }

    /**
     * 고정 길이 형식의 파일을 읽는 Reader 설정
     */
    @Bean
    public FlatFileItemReader<Trade> fileItemReader() {
        DefaultLineMapper<Trade> lineMapper = new DefaultLineMapper<>();
        lineMapper.setLineTokenizer(fixedFileTokenizer());
        lineMapper.setFieldSetMapper(fieldSetMapper());

        return new FlatFileItemReader<>(new ClassPathResource("/META-INF/spring/teststream.ImportTradeDataStep.txt"), lineMapper);
    }

    /**
     * 데이터 유효성 검사는 생략 (간단한 구현을 위해)
     */

    /**
     * DB에 데이터를 저장하는 DAO 구성
     */
    @Bean
    public JdbcTradeDao tradeDao() {
        JdbcTradeDao dao = new JdbcTradeDao();
        dao.setDataSource(dataSource);
        dao.setIncrementer(incrementer());
        return dao;
    }

    @Bean
    public DataFieldMaxValueIncrementer incrementer() {
        HsqlMaxValueIncrementer incrementer = new HsqlMaxValueIncrementer();
        incrementer.setDataSource(dataSource);
        incrementer.setIncrementerName("TRADE_SEQ");
        incrementer.setColumnName("ID");
        return incrementer;
    }

    @Bean
    public TradeWriter tradeWriter() {
        TradeWriter writer = new TradeWriter();
        writer.setDao(tradeDao());
        return writer;
    }

    /**
     * 결과를 파일로 출력
     */
    @Bean
    public FlatFileItemWriter<Trade> fileItemWriter1() {
        FlatFileItemWriter<Trade> writer = new FlatFileItemWriter<>(new FileSystemResource("target/test-outputs/CustomerReport1.txt"), new PassThroughLineAggregator<>());
        writer.setName("fw1");
        return writer;
    }

    /**
     * 결과를 파일로 출력
     */
    @Bean
    public FlatFileItemWriter<Trade> fileItemWriter2() {
        FlatFileItemWriter<Trade> writer = new FlatFileItemWriter<>(new FileSystemResource("target/test-outputs/CustomerReport2.txt"), new PassThroughLineAggregator<>());
        writer.setName("fw2");
        return writer;
    }

    /**
     * tradeDao() 와 fileItemWriter() 를 묶어서 실행
     */
    @Bean
    public CompositeItemWriter<Trade> compositeWriter() {
        return new CompositeItemWriter<>(tradeWriter(), fileItemWriter1(), fileItemWriter2());
    }

    @Bean
    public Step compositeItemWriterStep() {
        return new StepBuilder("compositeItemWriterStep1", jobRepository)
                .<Trade, Trade>chunk(1)
                .transactionManager(transactionManager)
                .reader(fileItemReader())
                .writer(compositeWriter())
                .build();
    }

    @Bean
    public Job compositeItemWriterJob() {
        return new JobBuilder("compositeItemWriterJob", jobRepository)
                .start(compositeItemWriterStep())
                .build();
    }

}
