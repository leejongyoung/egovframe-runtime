package org.egovframe.customer;

import org.springframework.batch.core.StepExecution;
import org.springframework.batch.item.ItemProcessor;

public class LegacyIdProcessor implements ItemProcessor<StepExecution, Long> {
    @Override
    public Long process(StepExecution execution) {
        return execution.getId();
    }
}
