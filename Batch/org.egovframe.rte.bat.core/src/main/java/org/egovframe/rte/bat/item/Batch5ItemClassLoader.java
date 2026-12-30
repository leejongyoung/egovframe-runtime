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

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.SecureClassLoader;
import java.util.Locale;

/** 해당 컨텍스트의 XML에 선언된 로컬 사용자 빈만 대상으로 하며 원본 JAR과 부모 로더는 건드리지 않습니다. */
final class Batch5ItemClassLoader extends SecureClassLoader {
    private final ConfigurableListableBeanFactory factory;
    private OriginalBatch5Loader originals;
    private Batch5Callbacks callbacks;

    Batch5ItemClassLoader(ConfigurableListableBeanFactory factory) {
        super(factory.getBeanClassLoader());
        this.factory = factory;
    }

    synchronized void adapt(AbstractBeanDefinition bean, String name) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded != null) {
            bean.setBeanClass(loaded);
            return;
        }
        String path = name.replace('.', '/') + ".class";
        URL resource = getParent().getResource(path);
        if (resource == null || !(resource.getProtocol().equals("file")
                || resource.toExternalForm().startsWith("jar:file:")
                || resource.toExternalForm().startsWith("jar:nested:"))) {
            return;
        }
        try {
            var connection = resource.openConnection();
            ClassReader reader;
            try (var input = connection.getInputStream()) {
                reader = new ClassReader(input);
            }
            var remapper = new Batch5ApiRemapper(getParent());
            var writer = new ClassWriter(0);
            reader.accept(new ClassRemapper(writer, remapper), 0);
            if (!remapper.changed()) {
                return;
            }
            URL source = resource;
            if (connection instanceof JarURLConnection jar) {
                source = jar.getJarFileURL();
                boolean signed = jar.getJarEntry().getCodeSigners() != null;
                if (!signed && jar.getJarFile().stream().anyMatch(entry ->
                        entry.getName().startsWith("META-INF/") && entry.getName().toUpperCase(Locale.ROOT).endsWith(".SF"))) {
                    throw new SecurityException("서명된 JAR에 서명되지 않은 사용자 클래스가 있습니다: " + name);
                }
                if (signed || OriginalBatch5Loader.sealed(jar)) {
                    if (originals == null) {
                        originals = new OriginalBatch5Loader(getParent());
                        if (factory instanceof DefaultSingletonBeanRegistry registry) {
                            registry.registerDisposableBean(OriginalBatch5Loader.class.getName() + "@" + name, originals::close);
                        }
                        callbacks = new Batch5Callbacks(originals, factory);
                    }
                    OriginalBatch5Factory.wrap(bean, originals.original(name, jar), callbacks);
                    return;
                }
            }
            byte[] linked = writer.toByteArray();
            bean.setBeanClass(defineClass(name, linked, 0, linked.length, new CodeSource(source, (CodeSigner[]) null)));
        } catch (IOException | ReflectiveOperationException | SecurityException | LinkageError e) {
            throw new BeanDefinitionStoreException("Batch 5 사용자 빈을 연결할 수 없습니다: " + name, e);
        }
    }
}
