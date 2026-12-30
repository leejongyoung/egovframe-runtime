/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.egovframe.rte.bat.item;

import org.egovframe.rte.bat.core.item.database.EgovJdbcBatchItemWriter;
import org.egovframe.rte.bat.core.item.database.support.EgovMethodMapItemPreparedStatementSetter;
import org.egovframe.rte.bat.core.item.file.transform.EgovFieldExtractor;
import org.egovframe.rte.bat.core.item.file.transform.EgovFixedLengthLineAggregator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.annotation.BeforeStep;
import org.springframework.batch.infrastructure.item.*;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineAggregator;
import org.springframework.batch.infrastructure.item.file.transform.FieldExtractor;
import org.springframework.batch.infrastructure.item.file.transform.LineAggregator;

import javax.sql.DataSource;
import java.io.IOException;

import static org.egovframe.rte.bat.item.DefaultItemStreams.xml;

/**
 * @author 서경석
 * @version 1.0
 * <pre>
 * 개정이력(Modification Information)
 *
 * 수정일		수정자				수정내용
 * ----------------------------------------------
 * 2014.11.05	서경석				최초 생성
 * 2014.11.28	표준프레임워크		공통컴포넌트 추가 적용 (패키지 변경)
 * 2017.02.15	장동한				시큐어코딩(ES)-부적절한 예외 처리[CWE-253, CWE-440, CWE-754]
 * </pre>
 * @since 2014.11.05
 */
public class DefaultItemWriter<T> implements ItemStreamWriter<T> {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultItemWriter.class);
    private static final String XML_CONF_FLAG_KEY = ".writer.xml.conf.flag";
    private static final String WRITER_RESOURCE_TYPE_KEY = ".writer.resource.type";
    private static final String WRITER_RESOURCE_NAME_KEY = ".writer.resource.name";
    private static final String WRITER_FIELD_NAMES_KEY = ".writer.field.names";
    private static final String WRITER_FIELD_RANGES_KEY = ".writer.field.ranges";
    private static final String WRITER_DELIMITER_KEY = ".writer.delimiter";
    private static final String WRITER_SQL_KEY = ".writer.sql";
    private static final String WRITER_PARAMS_KEY = ".writer.params";
    private static final String DELIMITED_FILE_TYPE = "delimitedFile";
    private static final String FIXED_LENGTH_FILE_TYPE = "fixedLengthFile";
    private static final String JDBC_DB_TYPE = "jdbcDb";

    /**
     * XML 설정 내용을 출력하기 위한 설정
     */
    boolean printXmlConf = false;

    /**
     * 실제 동작하는 Reader
     */
    private ItemWriter<T> writer;

    /**
     * 공통 설정
     */
    private String stepName;
    private JobParameters jobParameters;
    private String writerResourceType;

    /**
     * File 입력인 경우 사용되는 설정
     */
    private String resourceName;
    private String[] fieldNames;
    private String names;
    private String delimiter;
    private int[] fieldRanges;
    private String ranges;

    /**
     * DB 입력인 경우 사용되는 설정
     */
    private DataSource dataSource;
    private String sql;
    private String[] params;
    private String tempParams;

    public void setDataSource(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @BeforeStep
    public void beforeStep(StepExecution stepExecution) throws ClassNotFoundException {
        this.stepName = stepExecution.getStepName();
        this.jobParameters = stepExecution.getJobParameters();
        printXmlConf = Boolean.parseBoolean(jobParameters.getString(stepName + XML_CONF_FLAG_KEY));
        makeWriterConfigValue();
    }

    @Override
    public void open(ExecutionContext executionContext) throws ItemStreamException {
        makeItemWriter();
        if (this.writer instanceof ItemStream) {
            ((ItemStream) this.writer).open(executionContext);
        }
    }

    @Override
    public void update(ExecutionContext executionContext) throws ItemStreamException {
        if (this.writer instanceof ItemStream) {
            ((ItemStream) this.writer).update(executionContext);
        }
    }

    @Override
    public void close() throws ItemStreamException {
        if (this.writer instanceof ItemStream) {
            ((ItemStream) this.writer).close();
        }
    }

    @Override
    public void write(Chunk<? extends T> chunk) throws Exception {
        this.writer.write(chunk);
    }

    private void makeWriterConfigValue() {
        if (jobParameters.getString(stepName + WRITER_RESOURCE_TYPE_KEY) != null) {
            this.writerResourceType = jobParameters.getString(stepName + WRITER_RESOURCE_TYPE_KEY);
            if (DELIMITED_FILE_TYPE.equalsIgnoreCase(this.writerResourceType) || FIXED_LENGTH_FILE_TYPE.equalsIgnoreCase(this.writerResourceType)) {
                // 입력 리소스가 File인 경우 공통 처리 부분
                this.resourceName = jobParameters.getString(stepName + WRITER_RESOURCE_NAME_KEY);
                this.names = jobParameters.getString(stepName + WRITER_FIELD_NAMES_KEY);
                if (DELIMITED_FILE_TYPE.equalsIgnoreCase(this.writerResourceType)) {
                    this.delimiter = jobParameters.getString(stepName + WRITER_DELIMITER_KEY);
                    if (this.resourceName == null || this.delimiter == null || this.names == null) {
                        throw new RuntimeException(stepName + "스텝의 Writer 설정에서 resourceName, delimiter, names는 필수입니다. 다음 처럼 설정하세요.\n"
                                + stepName + WRITER_RESOURCE_NAME_KEY + "=file:./inputs/csvData.csv "
                                + stepName + WRITER_DELIMITER_KEY + "=, "
                                + stepName + WRITER_FIELD_NAMES_KEY + "=name,age ");
                    }
                } else {
                    this.ranges = jobParameters.getString(stepName + WRITER_FIELD_RANGES_KEY);
                    if (this.resourceName == null || ranges == null || this.names == null) {
                        throw new RuntimeException(stepName + "스텝의 Writer 설정에서 resourceName, fieldRanges, names는 필수입니다. 다음 처럼 설정하세요.\n"
                                + stepName + WRITER_RESOURCE_NAME_KEY + "=./target/test-outputs/txtOutput.txt "
                                + stepName + WRITER_FIELD_RANGES_KEY + "=9,2 "
                                + stepName + WRITER_FIELD_NAMES_KEY + "=name,age ");
                    }
                    String[] rangeArray = ranges.split(",");
                    this.fieldRanges = new int[rangeArray.length];
                    for (int idx = 0; idx < rangeArray.length; idx++) {
                        fieldRanges[idx] = Integer.parseInt(rangeArray[idx]);
                    }
                }
                this.fieldNames = names.split(",");
            } else if (JDBC_DB_TYPE.equalsIgnoreCase(this.writerResourceType)) {
                this.sql = jobParameters.getString(stepName + WRITER_SQL_KEY);
                tempParams = jobParameters.getString(stepName + WRITER_PARAMS_KEY);
                if (this.sql == null || tempParams == null) {
                    throw new RuntimeException(stepName + "스텝의 Writer 설정에서 sql, params는 필수입니다. 다음 처럼 설정하세요.\n"
                            + stepName + WRITER_SQL_KEY + "=UPDATE CUSTOMER set credit =? where name =? "
                            + stepName + WRITER_PARAMS_KEY + "=credit,name ");
                }
                this.params = tempParams.split(",");
            }
        } else {
            throw new RuntimeException(stepName
                    + WRITER_RESOURCE_TYPE_KEY + "=delimitedFile'처럼, 출력 리소스 타입을 Job 파라미터로 입력하세요.\n"
                    + "리소스 타입 종류) delimitedFile, fixedLengthFile, jdbcDb");
        }
    }

    private DelimitedLineAggregator<T> makeDelimitedLineAggregator(FieldExtractor<T> fieldExtractor) {
        DelimitedLineAggregator<T> lineAggregator = new DelimitedLineAggregator<T>();
        lineAggregator.setDelimiter(this.delimiter);
        lineAggregator.setFieldExtractor(fieldExtractor);
        return lineAggregator;
    }

    private EgovFixedLengthLineAggregator<T> makeEgovFixedLengthLineAggregator(FieldExtractor<T> fieldExtractor) {
        EgovFixedLengthLineAggregator<T> lineAggregator = new EgovFixedLengthLineAggregator<T>();
        lineAggregator.setFieldExtractor(fieldExtractor);
        lineAggregator.setFieldRanges(fieldRanges);
        return lineAggregator;
    }

    private FieldExtractor<T> makeFieldExtractor() {
        EgovFieldExtractor<T> fieldExtractor = new EgovFieldExtractor<T>();
        fieldExtractor.setNames(this.fieldNames);
        fieldExtractor.afterPropertiesSet();
        return fieldExtractor;
    }

    // 2026.02.28 KISA 보안취약점 조치
    // Job 파라미터에 따른 다중 타입 Writer 생성 - Job 파라미터 값 검증 및 Writer 생성 실패 시 자원 해제
    private void makeItemWriter() {
        if (DELIMITED_FILE_TYPE.equalsIgnoreCase(this.writerResourceType) || FIXED_LENGTH_FILE_TYPE.equalsIgnoreCase(this.writerResourceType)) {
            FieldExtractor<T> fieldExtractor = makeFieldExtractor();
            LineAggregator<T> lineAggregator = null;
            if (DELIMITED_FILE_TYPE.equalsIgnoreCase(this.writerResourceType)) {
                lineAggregator = makeDelimitedLineAggregator(fieldExtractor);
            } else {
                lineAggregator = makeEgovFixedLengthLineAggregator(fieldExtractor);
            }
            try {
                FlatFileItemWriter<T> fileWriter = new DefaultItemStreams.FileWriter<>(resourceName, lineAggregator, stepName);
                fileWriter.afterPropertiesSet();
                this.writer = fileWriter;
            } catch (IllegalArgumentException e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 File을 write 하기 위한 FlatFileItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            } catch (IllegalStateException e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 File을 write 하기 위한 FlatFileItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            } catch (IOException e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 File을 write 하기 위한 FlatFileItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            } catch (Exception e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 File을 write 하기 위한 FlatFileItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            }
        } else if (JDBC_DB_TYPE.equalsIgnoreCase(this.writerResourceType)) {
            EgovMethodMapItemPreparedStatementSetter<T> preparedStatementSetter = new EgovMethodMapItemPreparedStatementSetter<T>();
            this.writer = new EgovJdbcBatchItemWriter<T>();
            // 2026.02.28 KISA 보안취약점 조치
            try {
                ((EgovJdbcBatchItemWriter<T>) this.writer).setDataSource(this.dataSource);
                ((EgovJdbcBatchItemWriter<T>) this.writer).setParams(this.params);
                ((EgovJdbcBatchItemWriter<T>) this.writer).setSql(this.sql);
                ((EgovJdbcBatchItemWriter<T>) this.writer).setItemPreparedStatementSetter(preparedStatementSetter);
                ((EgovJdbcBatchItemWriter<T>) this.writer).setAssertUpdates(true);
                ((EgovJdbcBatchItemWriter<T>) this.writer).afterPropertiesSet();
            } catch (IllegalArgumentException e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 DB을 write 하기 위한 EgovJdbcBatchItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            } catch (IllegalStateException e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 DB을 write 하기 위한 EgovJdbcBatchItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            } catch (Exception e) {
                closeWriterOnFailure();
                throw new RuntimeException("[" + e.getClass().getSimpleName() + "] " + this.writerResourceType + " 타입의 DB을 write 하기 위한 EgovJdbcBatchItemWriter 생성에 실패 하였습니다. : " + e.getMessage(), e);
            }
        }
        if (printXmlConf) {
            LOGGER.info("======= {} WRITER 설정(XML 버전) =========\n{}================================================", stepName, xmlConfig());
        }
    }

    // 2026.03.24 KISA 보안취약점 조치
    // makeItemWriter 초기화 실패 시 생성된 writer 자원 해제
    private void closeWriterOnFailure() {
        if (this.writer != null) {
            try {
                if (this.writer instanceof ItemStream) {
                    ((ItemStream) this.writer).close();
                }
            } catch (ItemStreamException e) {
                LOGGER.debug("[" + e.getClass().getSimpleName() + "] Writer close failed during cleanup after init failure: {}", e.getMessage());
            } catch (Exception e) {
                LOGGER.debug("[" + e.getClass().getSimpleName() + "] Writer close failed during cleanup after init failure: {}", e.getMessage());
            } finally {
                this.writer = null;
            }
        }
    }

    String xmlConfig() {
        if (JDBC_DB_TYPE.equalsIgnoreCase(writerResourceType)) {
            return """
                    <bean id="%s.writer" class="org.egovframe.rte.bat.core.item.database.EgovJdbcBatchItemWriter">
                      <property name="assertUpdates" value="true"/>
                      <property name="itemPreparedStatementSetter">
                        <bean class="org.egovframe.rte.bat.core.item.database.support.EgovMethodMapItemPreparedStatementSetter"/>
                      </property>
                      <property name="sql" value="%s"/>
                      <property name="params" value="%s"/>
                      <property name="dataSource" ref="dataSource"/>
                    </bean>
                    """.formatted(xml(stepName), xml(sql), xml(tempParams));
        }
        boolean delimited = DELIMITED_FILE_TYPE.equalsIgnoreCase(writerResourceType);
        return """
                <bean id="%1$s.writer" class="%2$s" scope="step">
                  <constructor-arg index="0" value="%3$s"/>
                  <constructor-arg index="1">
                    <bean class="%4$s">
                      <property name="%5$s" value="%6$s"/>
                      <property name="fieldExtractor">
                        <bean class="org.egovframe.rte.bat.core.item.file.transform.EgovFieldExtractor">
                          <property name="names" value="%7$s"/>
                        </bean>
                      </property>
                    </bean>
                  </constructor-arg>
                  <constructor-arg index="2" value="%1$s"/>
                </bean>
                """.formatted(xml(stepName), DefaultItemStreams.FileWriter.class.getName(), xml(resourceName),
                        delimited ? DelimitedLineAggregator.class.getName() : EgovFixedLengthLineAggregator.class.getName(),
                        delimited ? "delimiter" : "fieldRanges", xml(delimited ? delimiter : ranges), xml(names));
    }
}
