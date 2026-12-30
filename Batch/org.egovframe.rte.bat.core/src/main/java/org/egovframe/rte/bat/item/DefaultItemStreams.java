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
import org.springframework.batch.core.step.Step;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamSupport;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.LineMapper;
import org.springframework.batch.infrastructure.item.file.transform.LineAggregator;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.util.ClassUtils;
import org.springframework.util.ResourceUtils;

import javax.sql.DataSource;
import java.io.FileNotFoundException;

/** 기본 위임체와 생성 XML이 같은 스텝 체크포인트를 사용하기 위한 스트림입니다. */
public final class DefaultItemStreams {
    private DefaultItemStreams() {
    }

    // XML의 name은 빈 ID와 다를 수 있습니다. open에서 선택한 키를 다음 실행의 설정으로 재사용하지 않습니다.
    private record Checkpoint(String id, String explicit) {
        static Checkpoint fromBean(String beanName, ItemStreamSupport stream) {
            String id = ScopedProxyUtils.isScopedTarget(beanName) ? ScopedProxyUtils.getOriginalBeanName(beanName) : beanName;
            String name = stream.getName();
            return new Checkpoint(id, ClassUtils.getShortName(stream.getClass()).equals(name) ? null : name);
        }

        String select(ExecutionContext context, String legacy, boolean writer, boolean saveState) {
            String key = explicit != null ? explicit : id;
            String scoped = ScopedProxyUtils.getTargetBeanName(id);
            String found = null;
            for (String prefix : new String[] {id, scoped, legacy, explicit}) {
                if (prefix == null || prefix.equals(found)) {
                    continue;
                }
                Object position = context.get(prefix + (writer ? ".current.count" : ".read.count"));
                Object extra = context.get(prefix + (writer ? ".written" : ".read.count.max"));
                if (position == null && extra == null) {
                    continue;
                }
                boolean valid = writer
                        ? position instanceof Long offset && offset >= 0 && extra instanceof Long lines && lines >= 0
                        : position instanceof Integer count && count >= 0
                                && (extra == null || extra instanceof Integer max && max >= count);
                if (!valid) {
                    throw new ItemStreamException("불완전한 체크포인트: " + prefix);
                }
                if (found != null) {
                    throw new ItemStreamException("중복된 체크포인트: " + found + ", " + prefix);
                }
                found = prefix;
            }
            if (found != null) {
                if (!saveState || (explicit != null && !explicit.equals(found))) {
                    throw new ItemStreamException("저장 설정과 체크포인트가 일치하지 않습니다: " + key);
                }
                return found;
            }
            // 다른 스트림의 키를 추측하거나 기존 출력을 새 파일로 열지 않습니다.
            if (context.containsKey(Step.STEP_TYPE_KEY) || context.entrySet().stream().anyMatch(entry -> {
                String field = entry.getKey();
                return field.endsWith(".read.count") || field.endsWith(".read.count.max")
                        || field.endsWith(".current.count") || field.endsWith(".written");
            })) {
                throw new ItemStreamException("재시작할 체크포인트가 없습니다: " + key);
            }
            return key;
        }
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
        private Checkpoint checkpoint;

        public FileReader(LineMapper<T> mapper) {
            super(mapper);
        }

        public FileReader(String path, LineMapper<T> mapper, String stepName) {
            super(file(path), mapper);
            checkpoint = new Checkpoint(stepName + ".reader", null);
        }

        @Override
        public void setBeanName(String name) {
            if (checkpoint == null) {
                checkpoint = Checkpoint.fromBean(name, this);
            }
            super.setBeanName(name);
        }

        @Override
        public void open(ExecutionContext context) {
            setName(checkpoint.select(context, FlatFileItemReader.class.getSimpleName(), false, isSaveState()));
            super.open(context);
        }
    }

    public static class JdbcReader<T> extends JdbcCursorItemReader<T> {
        private Checkpoint checkpoint;

        public JdbcReader(DataSource dataSource, String sql, RowMapper<T> mapper) {
            super(dataSource, sql, mapper);
        }

        public JdbcReader(DataSource dataSource, String sql, RowMapper<T> mapper, String stepName, String[] params) {
            super(dataSource, sql, mapper);
            checkpoint = new Checkpoint(stepName + ".reader", null);
            if (params.length > 0) {
                setPreparedStatementSetter(new ArgumentPreparedStatementSetter(params));
            }
        }

        @Override
        public void setBeanName(String name) {
            if (checkpoint == null) {
                checkpoint = Checkpoint.fromBean(name, this);
            }
            super.setBeanName(name);
        }

        @Override
        public void open(ExecutionContext context) {
            setName(checkpoint.select(context, JdbcCursorItemReader.class.getSimpleName(), false, isSaveState()));
            super.open(context);
        }
    }

    public static class FileWriter<T> extends FlatFileItemWriter<T> {
        private Checkpoint checkpoint;
        private boolean saveState = true;

        public FileWriter(LineAggregator<T> aggregator) {
            super(aggregator);
        }

        public FileWriter(String path, LineAggregator<T> aggregator, String stepName) {
            super(file(path), aggregator);
            checkpoint = new Checkpoint(stepName + ".writer", null);
        }

        @Override
        public void setBeanName(String name) {
            if (checkpoint == null) {
                checkpoint = Checkpoint.fromBean(name, this);
            }
            super.setBeanName(name);
        }

        @Override
        public void setSaveState(boolean saveState) {
            super.setSaveState(saveState);
            this.saveState = saveState;
        }

        @Override
        public void open(ExecutionContext context) {
            setName(checkpoint.select(context, FlatFileItemWriter.class.getSimpleName(), true, saveState));
            super.open(context);
        }
    }

    static String xml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("\t", "&#9;").replace("\n", "&#10;").replace("\r", "&#13;");
    }
}
