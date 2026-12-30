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

import org.springframework.aop.scope.ScopedProxyUtils;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.LineMapper;
import org.springframework.batch.infrastructure.item.file.transform.LineAggregator;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.util.ResourceUtils;

import javax.sql.DataSource;
import java.io.FileNotFoundException;

/** 기본 위임체와 생성 XML이 같은 스텝 체크포인트를 사용하기 위한 스트림입니다. */
public final class DefaultItemStreams {
    private DefaultItemStreams() {
    }

    // BeanNameAware 호출 이후, 파일을 열거나 커서를 이동하기 전에 이름을 결정합니다.
    // 이전 이름을 복사하면 다음 재시작 때 오래된 위치가 남으므로 원래 키에 계속 기록합니다.
    private static String checkpoint(ExecutionContext context, String name, String legacy, boolean writer) {
        String found = null;
        for (String prefix : new String[] {name, legacy, ScopedProxyUtils.getTargetBeanName(name)}) {
            boolean position = context.containsKey(prefix + (writer ? ".current.count" : ".read.count"));
            boolean extra = context.containsKey(prefix + (writer ? ".written" : ".read.count.max"));
            if (!position && !extra) {
                continue;
            }
            if (!position || (writer && !extra)) {
                throw new ItemStreamException("불완전한 체크포인트: " + prefix);
            }
            if (found != null) {
                throw new ItemStreamException("중복된 체크포인트: " + found + ", " + prefix);
            }
            found = prefix;
        }
        return found == null ? name : found;
    }

    private static FileSystemResource file(String path) {
        if (!path.startsWith(ResourceUtils.FILE_URL_PREFIX)) {
            return new FileSystemResource(path);
        }
        try {
            return new FileSystemResource(ResourceUtils.getFile(path));
        } catch (FileNotFoundException e) {
            throw new IllegalArgumentException("파일 경로를 해석할 수 없습니다: " + path, e);
        }
    }

    public static class FileReader<T> extends FlatFileItemReader<T> {
        private final String name;

        public FileReader(String path, LineMapper<T> mapper, String stepName) {
            super(file(path), mapper);
            name = stepName + ".reader";
        }

        @Override
        public void open(ExecutionContext context) {
            setName(checkpoint(context, name, FlatFileItemReader.class.getSimpleName(), false));
            super.open(context);
        }
    }

    public static class JdbcReader<T> extends JdbcCursorItemReader<T> {
        private final String name;

        public JdbcReader(DataSource dataSource, String sql, RowMapper<T> mapper, String stepName, String[] params) {
            super(dataSource, sql, mapper);
            name = stepName + ".reader";
            if (params.length > 0) {
                setPreparedStatementSetter(new ArgumentPreparedStatementSetter(params));
            }
        }

        @Override
        public void open(ExecutionContext context) {
            setName(checkpoint(context, name, JdbcCursorItemReader.class.getSimpleName(), false));
            super.open(context);
        }
    }

    public static class FileWriter<T> extends FlatFileItemWriter<T> {
        private final String name;

        public FileWriter(String path, LineAggregator<T> aggregator, String stepName) {
            super(file(path), aggregator);
            name = stepName + ".writer";
        }

        @Override
        public void open(ExecutionContext context) {
            setName(checkpoint(context, name, FlatFileItemWriter.class.getSimpleName(), true));
            super.open(context);
        }
    }

    static String xml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("\t", "&#9;").replace("\n", "&#10;").replace("\r", "&#13;");
    }
}
