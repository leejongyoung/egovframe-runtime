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

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.SecureClassLoader;
import java.util.jar.Attributes;

/** 해당 컨텍스트의 XML에 선언된 로컬 사용자 빈만 대상으로 하며 원본 JAR과 부모 로더는 건드리지 않습니다. */
final class Batch5ItemClassLoader extends SecureClassLoader {
    Batch5ItemClassLoader(ClassLoader parent) {
        super(parent);
    }

    synchronized Class<?> adapt(String name) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded != null) {
            return loaded;
        }
        String path = name.replace('.', '/') + ".class";
        URL resource = getParent().getResource(path);
        if (resource == null || !(resource.getProtocol().equals("file")
                || resource.toExternalForm().startsWith("jar:file:")
                || resource.toExternalForm().startsWith("jar:nested:"))) {
            return null;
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
                return null;
            }
            URL source = resource;
            if (connection instanceof JarURLConnection jar) {
                var manifest = jar.getManifest();
                String sealed = manifest == null ? null : manifest.getMainAttributes().getValue(Attributes.Name.SEALED);
                var attributes = manifest == null ? null : manifest.getAttributes(path.substring(0, path.lastIndexOf('/') + 1));
                if (jar.getJarEntry().getCodeSigners() != null || Boolean.parseBoolean(sealed)
                        || attributes != null && Boolean.parseBoolean(attributes.getValue(Attributes.Name.SEALED))) {
                    throw new BeanDefinitionStoreException("서명 또는 봉인된 Batch 5 클래스는 변환할 수 없습니다: " + name);
                }
                source = jar.getJarFileURL();
            }
            byte[] linked = writer.toByteArray();
            return defineClass(name, linked, 0, linked.length, new CodeSource(source, (CodeSigner[]) null));
        } catch (IOException | LinkageError e) {
            throw new BeanDefinitionStoreException("Batch 5 사용자 빈을 연결할 수 없습니다: " + name, e);
        }
    }
}
