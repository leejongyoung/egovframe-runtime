package org.egovframe.rte.bat.core.operation;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;

import org.springframework.batch.core.job.JobKeyGenerator;
import org.springframework.batch.core.job.parameters.JobParameter;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.util.DigestUtils;

/** Batch 5 기본 키로 생성한 JDBC 저장소에서만 사용합니다. 기존 키와 새 키를 혼용하지 않습니다. */
public final class EgovBatch5JobKeyGenerator implements JobKeyGenerator {
    @Override
    public String generateKey(JobParameters source) {
        // Batch 6의 JobParameter.toString()은 이름까지 포함해 기존 JOB_KEY와 다릅니다.
        StringBuilder key = new StringBuilder();
        source.getIdentifyingParameters().stream().sorted(Comparator.comparing(JobParameter::name))
                .forEach(p -> key.append(p.name()).append("={value=").append(p.value())
                        .append(", type=").append(p.type()).append(", identifying=true};"));
        return DigestUtils.md5DigestAsHex(key.toString().getBytes(StandardCharsets.UTF_8));
    }
}
