package org.egovframe.customer;

import org.springframework.batch.item.ItemProcessor;
import org.springframework.batch.item.file.FlatFileItemReader;

// 이 호출은 처리 중에만 실행됩니다. 재시작할 때까지 링크 오류를 미루면 안 됩니다.
public class LegacyProcessor implements ItemProcessor<String, String> {
    @Override
    public String process(String item) {
        return new FlatFileItemReader<String>().getName() + item;
    }
}
