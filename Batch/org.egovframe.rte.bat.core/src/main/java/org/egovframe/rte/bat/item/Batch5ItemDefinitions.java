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

import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanDefinitionVisitor;
import org.springframework.beans.factory.support.AbstractBeanDefinition;

/** XML의 외부 참조는 그대로 두고, 내부 빈과 컬렉션 안의 Batch 5 정의까지 방문합니다. */
final class Batch5ItemDefinitions extends BeanDefinitionVisitor {
    private static final String OLD = "org.springframework.batch.item.";
    private static final String CURRENT = "org.springframework.batch.infrastructure.item.";

    private final ClassLoader parent;
    private Batch5ItemClassLoader loader;

    Batch5ItemDefinitions(ClassLoader parent) {
        // SQL, 경로, SpEL, 사용자 클래스명 등의 문자열은 치환하지 않습니다.
        super(value -> value);
        this.parent = parent;
    }

    @Override
    protected void visitBeanClassName(BeanDefinition bean) {
        String type = bean.getBeanClassName();
        if (type == null || bean.getFactoryMethodName() != null) {
            return;
        }
        if (!type.startsWith(OLD)) {
            if (bean instanceof AbstractBeanDefinition definition && !definition.hasBeanClass()
                    && !type.startsWith("org.springframework.") && !type.startsWith("java.")
                    && !type.contains("/") && !type.contains("{")) {
                adaptUserClass(definition, type);
            }
            return;
        }
        String item = type.substring(OLD.length());
        switch (item) {
            case "file.FlatFileItemReader" -> migrate(bean, DefaultItemStreams.FileReader.class.getName(), "lineMapper");
            case "file.FlatFileItemWriter" -> migrate(bean, DefaultItemStreams.FileWriter.class.getName(), "lineAggregator");
            case "database.JdbcCursorItemReader" -> migrate(bean, DefaultItemStreams.JdbcReader.class.getName(),
                    "dataSource", "sql", "rowMapper");
            case "file.transform.BeanWrapperFieldExtractor" -> migrate(bean, CURRENT + item, "names");
            case "file.transform.FixedLengthTokenizer" -> migrate(bean, CURRENT + item, "columns");
            case "file.transform.FormatterLineAggregator" -> migrate(bean, CURRENT + item, "format");
            case "file.transform.RegexLineTokenizer" -> migrate(bean, CURRENT + item, "regex");
            case "file.transform.PatternMatchingCompositeLineTokenizer" -> migrate(bean, CURRENT + item, "tokenizers");
            case "file.mapping.PatternMatchingCompositeLineMapper" -> migrate(bean, CURRENT + item, "tokenizers", "fieldSetMappers");
            case "support.CompositeItemWriter", "support.CompositeItemReader", "support.CompositeItemProcessor" ->
                    migrate(bean, CURRENT + item, "delegates");
            case "support.SynchronizedItemStreamReader", "support.SynchronizedItemStreamWriter" ->
                    migrate(bean, CURRENT + item, "delegate");
            case "database.JdbcBatchItemWriter", "database.BeanPropertyItemSqlParameterSourceProvider",
                    "database.support.ColumnMapItemPreparedStatementSetter", "support.ClassifierCompositeItemWriter" ->
                    bean.setBeanClassName(CURRENT + item);
            default -> {
                if (item.startsWith("file.mapping.") || item.startsWith("file.transform.")
                        || item.startsWith("file.separator.")) {
                    bean.setBeanClassName(CURRENT + item);
                }
            }
        }
    }

    private void adaptUserClass(AbstractBeanDefinition bean, String type) {
        if (loader == null) {
            loader = new Batch5ItemClassLoader(parent);
        }
        Class<?> linked = loader.adapt(type);
        if (linked != null) {
            // 빈 팩토리의 로더를 교체하면 같은 컨텍스트의 비공개 JPA 프록시가 깨집니다.
            bean.setBeanClass(linked);
        }
    }

    private static void migrate(BeanDefinition bean, String type, String... parameters) {
        bean.setBeanClassName(type);
        var properties = bean.getPropertyValues();
        var args = bean.getConstructorArgumentValues();
        for (int i = 0; i < parameters.length; i++) {
            String property = parameters[i];
            if (properties.contains(property) && !args.hasIndexedArgumentValue(i)) {
                args.addIndexedArgumentValue(i, properties.get(property));
                properties.removePropertyValue(property);
            }
        }
    }
}
