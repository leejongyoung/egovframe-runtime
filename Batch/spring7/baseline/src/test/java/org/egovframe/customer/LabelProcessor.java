package org.egovframe.customer;

import org.springframework.batch.item.ItemProcessor;

public class LabelProcessor implements ItemProcessor<String, String> {
    private final String prefix;

    public LabelProcessor(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String process(String item) {
        return prefix + ":" + item.strip();
    }
}
