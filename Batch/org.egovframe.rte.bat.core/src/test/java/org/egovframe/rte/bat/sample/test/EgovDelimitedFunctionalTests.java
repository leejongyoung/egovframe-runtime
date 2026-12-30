package org.egovframe.rte.bat.sample.test;

import org.egovframe.rte.bat.config.jobs.DelimitedIoJob;
import org.egovframe.rte.bat.sample.domain.trade.CustomerCredit;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.infrastructure.item.ItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.nio.file.Path;

/**
 * Delimited 방식으로 데이터처리를 수행하는 테스트
 *
 * @author 배치실행개발팀
 * @version 1.0
 * @see
 * @since 2012. 06.27
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = DelimitedIoJob.class)
public class EgovDelimitedFunctionalTests extends EgovAbstractIoSampleTests {

    @TempDir
    static Path outputDir;

    /**
     * 배치결과를 다시 읽을 때  reader 설정하는 메소드
     */
    @Override
    protected void pointReaderToOutput(ItemReader<CustomerCredit> reader) {
        FlatFileItemReader<?> fileReader = (FlatFileItemReader<?>) reader;
        fileReader.setResource(new FileSystemResource(outputDir.resolve("delimitedOutput.csv")));
    }

    /**
     * 잡파라미터를 설정하기 위한 메소드
     */
    @Override
    protected JobParameters getUniqueJobParameters() {
        return new JobParametersBuilder(super.getUniqueJobParameters())
                .addString("inputFile", "META-INF/spring/delimited.csv")
                .addString("outputFile", outputDir.resolve("delimitedOutput.csv").toString()).toJobParameters();
    }

}
