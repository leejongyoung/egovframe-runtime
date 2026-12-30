/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.jar.Attributes;

/** 사용자 클래스의 검증, 서명자와 패키지 봉인은 URLClassLoader가 원본 JAR에서 직접 처리합니다. */
final class OriginalBatch5Loader extends URLClassLoader {
    private static final String CONTRACTS = "/META-INF/egovframe/batch5/";
    private final Set<String> packages = new HashSet<>();

    OriginalBatch5Loader(ClassLoader parent) {
        super("egovframe-batch5", new URL[0], parent);
    }

    static boolean sealed(JarURLConnection jar) throws IOException {
        var manifest = jar.getManifest();
        if (manifest == null) {
            return false;
        }
        String path = jar.getEntryName();
        var attributes = manifest.getAttributes(path.substring(0, path.lastIndexOf('/') + 1));
        String value = attributes == null ? null : attributes.getValue(Attributes.Name.SEALED);
        return Boolean.parseBoolean(value != null ? value : manifest.getMainAttributes().getValue(Attributes.Name.SEALED));
    }

    synchronized Class<?> original(String name, JarURLConnection jar) throws IOException, ClassNotFoundException {
        URL source = jar.getJarFileURL();
        addURL(source);
        packages.add(packageName(name));
        Class<?> type = loadClass(name);
        var code = type.getProtectionDomain().getCodeSource();
        if (type.getClassLoader() != this || code == null || !source.equals(code.getLocation())
                || !Arrays.equals(jar.getJarEntry().getCodeSigners(), code.getCodeSigners())
                || type.getPackage().isSealed(source) != sealed(jar)) {
            throw new SecurityException("원본 JAR의 출처·서명자·봉인이 일치하지 않습니다: " + name);
        }
        return type;
    }

    private static String packageName(String name) {
        return name.substring(0, name.lastIndexOf('.') + 1);
    }

    @Override
    protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        Class<?> type = findLoadedClass(name);
        if (type == null && name.startsWith("org.springframework.batch.")) {
            // 이 모듈이 제공하는 이전 API만 격리합니다. 사용자 클래스 바이트는 여기서 정의하지 않습니다.
            String path = CONTRACTS + name.replace('.', '/') + ".class";
            try (var input = OriginalBatch5Loader.class.getResourceAsStream(path)) {
                if (input != null) {
                    byte[] api = input.readAllBytes();
                    type = defineClass(name, api, 0, api.length);
                }
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
        if (type == null) {
            type = packages.contains(packageName(name)) ? findClass(name) : getParent().loadClass(name);
        }
        if (resolve) {
            resolveClass(type);
        }
        return type;
    }
}
