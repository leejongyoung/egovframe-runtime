package org.egovframe.customer;

import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.StepExecutionListener;
import org.springframework.batch.item.ExecutionContext;
import org.springframework.batch.item.ItemStreamReader;

public class CityReader implements ItemStreamReader<String>, StepExecutionListener {
    private final ItemStreamReader<String> source;
    private String key;
    private int count;

    public CityReader(ItemStreamReader<String> source) {
        this.source = source;
    }

    @Override
    public void beforeStep(StepExecution step) {
        var sourceJar = getClass().getProtectionDomain().getCodeSource();
        if (sourceJar.getCodeSigners() == null || !getClass().getPackage().isSealed(sourceJar.getLocation())) {
            throw new IllegalStateException("리더의 원본 서명 또는 패키지 봉인 누락");
        }
        if (step.getJobParameters().getString("output") == null) {
            throw new IllegalStateException("출력 경로 누락");
        }
        key = "org.springframework.batch.item." + step.getStepName() + ".cities";
    }

    @Override
    public void open(ExecutionContext state) {
        count = state.getInt(key, 0);
        source.open(state);
    }

    @Override
    public String read() throws Exception {
        String city = source.read();
        if (city != null) {
            count++;
        }
        return city;
    }

    @Override
    public void update(ExecutionContext state) {
        source.update(state);
        state.putInt(key, count);
    }

    @Override
    public void close() {
        source.close();
    }
}
