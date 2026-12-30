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

import org.egovframe.rte.bat.core.item.file.mapping.EgovDefaultLineMapper;
import org.egovframe.rte.bat.core.item.file.transform.EgovFieldExtractor;
import org.springframework.aop.scope.ScopedProxyUtils;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.mapping.BeanWrapperFieldSetMapper;
import org.springframework.batch.infrastructure.item.file.mapping.DefaultLineMapper;
import org.springframework.batch.infrastructure.item.file.transform.BeanWrapperFieldExtractor;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineAggregator;
import org.springframework.batch.infrastructure.item.file.transform.Range;
import org.springframework.batch.infrastructure.item.file.transform.RangeArrayPropertyEditor;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanDefinitionHolder;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.config.TypedStringValue;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.GenericBeanDefinition;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.jdbc.core.BeanPropertyRowMapper;

/** 기존 기본 입출력 XML은 그대로 두고, 스텝 빈 생성 전에 체크포인트 처리만 연결합니다. */
public final class DefaultItemXmlInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext>, ImportBeanDefinitionRegistrar {

    @Override
    public void registerBeanDefinitions(AnnotationMetadata metadata, BeanDefinitionRegistry registry) {
        if (registry instanceof ConfigurableListableBeanFactory factory) {
            adaptDefinitions(factory);
        }
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        // XML 실행기는 최초 타입 조회 전에, Java 구성은 @ImportResource 처리 이후에 등록됩니다.
        context.addBeanFactoryPostProcessor(new BeanDefinitionRegistryPostProcessor() {
            @Override
            public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
                if (registry instanceof ConfigurableListableBeanFactory factory) {
                    adaptDefinitions(factory);
                }
            }

            @Override
            public void postProcessBeanFactory(ConfigurableListableBeanFactory factory) {
                factory.registerCustomEditor(Range[].class, RangeArrayPropertyEditor.class);
                adaptDefinitions(factory);
            }
        });
    }

    private static void adaptDefinitions(ConfigurableListableBeanFactory factory) {
        var batch5 = new Batch5ItemDefinitions(factory.getBeanClassLoader());
        for (String id : factory.getBeanDefinitionNames()) {
            BeanDefinition bean = factory.getBeanDefinition(id);
            if (id.endsWith(".reader") || id.endsWith(".writer")) {
                adapt(id, bean);
            }
            if (bean instanceof GenericBeanDefinition definition && definition.getResource() != null) {
                batch5.visitBeanDefinition(bean);
            }
        }
    }

    private static void adapt(String id, BeanDefinition bean) {
        String name = ScopedProxyUtils.isScopedTarget(id) ? ScopedProxyUtils.getOriginalBeanName(id) : id;
        boolean writer = name.endsWith(".writer");
        if (!"step".equals(bean.getScope())
                || bean.getFactoryMethodName() != null || bean.getParentName() != null
                || bean.getPropertyValues().contains("name") || bean.getPropertyValues().contains("saveState")) {
            return;
        }
        String step = name.substring(0, name.lastIndexOf('.'));
        if (matches(bean, writer ? FlatFileItemWriter.class : FlatFileItemReader.class)) {
            adaptFile(bean, step, writer);
        } else if (!writer && matches(bean, JdbcCursorItemReader.class)) {
            adaptCursor(bean, step);
        }
    }

    private static boolean matches(BeanDefinition bean, Class<?> type) {
        String name = type.getName();
        return name.equals(bean.getBeanClassName()) || name.replace(".infrastructure.item.", ".item.").equals(bean.getBeanClassName());
    }

    // Batch 5는 속성, Batch 6은 인덱스 또는 선언 순서로 생성자 인수를 출력했습니다.
    private static Object argument(BeanDefinition bean, int index, String property) {
        var args = bean.getConstructorArgumentValues();
        if (args.isEmpty()) {
            return bean.getPropertyValues().get(property);
        }
        var indexed = args.getIndexedArgumentValues().get(index);
        if (indexed != null) {
            return indexed.getValue();
        }
        var generic = args.getGenericArgumentValues();
        return index < generic.size() ? generic.get(index).getValue() : null;
    }

    private static BeanDefinition nested(Object value) {
        return value instanceof BeanDefinitionHolder holder ? holder.getBeanDefinition() : null;
    }

    private static void adaptFile(BeanDefinition bean, String step, boolean writer) {
        String strategy = writer ? "lineAggregator" : "lineMapper";
        Object resource = argument(bean, 0, "resource");
        Object delegate = argument(bean, 1, strategy);
        BeanDefinition mapper = nested(delegate);
        if (mapper == null) {
            return;
        }
        BeanDefinition file = nested(resource);
        boolean easyBatch = file != null && FileSystemResource.class.getName().equals(file.getBeanClassName());
        if (easyBatch) {
            resource = argument(file, 0, "path");
        }
        if (!(resource instanceof TypedStringValue)) {
            return;
        }
        if (writer) {
            BeanDefinition extractor = nested(mapper.getPropertyValues().get("fieldExtractor"));
            Class<?> expected = easyBatch ? BeanWrapperFieldExtractor.class : EgovFieldExtractor.class;
            if (extractor == null || !expected.getName().equals(extractor.getBeanClassName())) {
                return;
            }
            if (matches(mapper, DelimitedLineAggregator.class)) {
                mapper.setBeanClassName(DelimitedLineAggregator.class.getName());
            }
        } else if (easyBatch) {
            BeanDefinition fields = nested(mapper.getPropertyValues().get("fieldSetMapper"));
            if (!DefaultLineMapper.class.getName().equals(mapper.getBeanClassName()) || fields == null
                    || !BeanWrapperFieldSetMapper.class.getName().equals(fields.getBeanClassName())) {
                return;
            }
        } else if (!EgovDefaultLineMapper.class.getName().equals(mapper.getBeanClassName())) {
            return;
        }
        var properties = bean.getPropertyValues();
        properties.removePropertyValue("resource");
        properties.removePropertyValue(strategy);
        bean.setBeanClassName((writer ? DefaultItemStreams.FileWriter.class : DefaultItemStreams.FileReader.class).getName());
        var args = bean.getConstructorArgumentValues();
        args.clear();
        args.addIndexedArgumentValue(0, resource);
        args.addIndexedArgumentValue(1, delegate);
        args.addIndexedArgumentValue(2, step);
    }

    private static void adaptCursor(BeanDefinition bean, String step) {
        Object source = argument(bean, 0, "dataSource");
        Object sql = argument(bean, 1, "sql");
        Object delegate = argument(bean, 2, "rowMapper");
        BeanDefinition mapper = nested(delegate);
        if (!(source instanceof RuntimeBeanReference ref) || !"dataSource".equals(ref.getBeanName())
                || !(sql instanceof TypedStringValue) || mapper == null || !BeanPropertyRowMapper.class.getName().equals(mapper.getBeanClassName())
                || !mapper.getPropertyValues().contains("mappedClass")) {
            return;
        }
        var properties = bean.getPropertyValues();
        properties.removePropertyValue("dataSource");
        properties.removePropertyValue("sql");
        properties.removePropertyValue("rowMapper");
        bean.setBeanClassName(DefaultItemStreams.JdbcReader.class.getName());
        var args = bean.getConstructorArgumentValues();
        args.clear();
        args.addIndexedArgumentValue(0, source);
        args.addIndexedArgumentValue(1, sql);
        args.addIndexedArgumentValue(2, delegate);
        args.addIndexedArgumentValue(3, step);
        // EasyBatch XML의 preparedStatementSetter 속성은 Spring이 생성자 호출 후 적용합니다.
        args.addIndexedArgumentValue(4, new String[0]);
    }
}
