package org.egovframe.transition;

import java.util.Map;

import org.egovframe.rte.bat.core.operation.EgovBatch5JobKeyGenerator;
import org.egovframe.rte.bat.core.operation.EgovJobExecutionPolicyLauncher;
import org.egovframe.rte.itl.integration.message.simple.SimpleMessage;
import org.egovframe.rte.psl.data.jpa.audit.EgovMdcAuditorAware;
import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportResource;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.integration.channel.DirectChannel;
import org.springframework.integration.channel.QueueChannel;
import org.springframework.integration.dsl.IntegrationFlow;
import org.springframework.transaction.annotation.Isolation;

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableJpaAuditing
@EnableBatchProcessing
// 기본값 SERIALIZABLE은 PostgreSQL에서 병렬 Step 시작을 직렬화 충돌로 실패시킬 수 있습니다.
@EnableJdbcJobRepository(isolationLevelForCreate = Isolation.READ_COMMITTED)
@ImportResource({"classpath:legacy-batch6-cursor.xml", "classpath:legacy-files.xml"})
class Candidate {
    @Configuration(proxyBeanMethods = false)
    @ImportResource({"classpath:legacy-cursor.xml", "classpath:custom-batch5.xml", "classpath:customer-reader.xml"})
    static class LegacyBatch5 {
    }

    @Bean
    EgovMdcAuditorAware auditor() {
        return new EgovMdcAuditorAware();
    }

    @Bean
    EgovBatch5JobKeyGenerator jobKeyGenerator() {
        return new EgovBatch5JobKeyGenerator();
    }

    @Bean
    SyncTaskExecutor taskExecutor() {
        return new SyncTaskExecutor();
    }

    @Bean
    EgovJobExecutionPolicyLauncher policy(JobOperator operator, JobRepository repository) {
        return new EgovJobExecutionPolicyLauncher(operator, repository);
    }

    @Bean
    DirectChannel requests() {
        return new DirectChannel();
    }

    @Bean
    QueueChannel replies() {
        return new QueueChannel(1);
    }

    @Bean
    IntegrationFlow lookup(ParcelRepository parcels) {
        return IntegrationFlow.from(requests())
                .<SimpleMessage, SimpleMessage>transform(request -> {
                    var parcel = parcels.findById((Long) request.getBody().get("id")).orElseThrow();
                    return new SimpleMessage(request.getHeader(), Map.of("name", parcel.name), request.getAttachments());
                })
                .channel(replies()).get();
    }
}
