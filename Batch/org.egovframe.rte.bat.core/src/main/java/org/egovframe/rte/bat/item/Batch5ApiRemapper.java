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

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.Remapper;
import org.springframework.beans.factory.BeanDefinitionStoreException;

import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;

/** 위치가 바뀐 타입만 연결합니다. 문자열 상수(체크포인트 키 포함)는 변경하지 않습니다. */
final class Batch5ApiRemapper extends Remapper {
    private static final String BATCH = "org/springframework/batch/";
    private static final String CORE = BATCH + "core/";
    private final ClassLoader loader;
    private final Map<String, Class<?>> targets = new HashMap<>();

    Batch5ApiRemapper(ClassLoader loader) {
        super(Opcodes.ASM9);
        this.loader = loader;
    }

    boolean changed() {
        return !targets.isEmpty();
    }

    @Override
    public String map(String name) {
        if (name.startsWith(BATCH + "item/") || name.startsWith(BATCH + "repeat/")) {
            return resolve(name, BATCH + "infrastructure/" + name.substring(BATCH.length()));
        }
        if (!name.startsWith(CORE)) {
            return name;
        }
        String type = name.substring(CORE.length());
        String group = switch (type) {
            case "StepExecution", "StepContribution", "Step" -> "step/";
            case "JobExecution", "JobInstance", "Job", "JobInterruptedException" -> "job/";
            case "JobParameters", "JobParameter", "JobParametersBuilder" -> "job/parameters/";
            case "ItemReadListener", "ItemWriteListener", "ItemProcessListener", "SkipListener", "StepListener",
                    "StepExecutionListener", "JobExecutionListener" -> "listener/";
            default -> null;
        };
        return group == null ? name : resolve(name, CORE + group + type);
    }

    private String resolve(String source, String target) {
        if (!targets.containsKey(source)) {
            try {
                targets.put(source, Class.forName(target.replace('/', '.'), false, loader));
            } catch (ClassNotFoundException e) {
                throw incompatible(source, e);
            }
        }
        return target;
    }

    // JVM은 호출 시점까지 링크 오류를 미룰 수 있으므로, 파일을 열기 전에 서명을 확인합니다.
    @Override
    public String mapMethodName(String owner, String name, String descriptor) {
        if (!owner.equals(map(owner))) {
            Class<?> target = targets.get(owner);
            try {
                var method = MethodType.fromMethodDescriptorString(mapMethodDesc(descriptor), loader);
                if ("<init>".equals(name)) {
                    target.getDeclaredConstructor(method.parameterArray());
                } else if (target.getMethod(name, method.parameterArray()).getReturnType() != method.returnType()) {
                    throw new NoSuchMethodException("반환 타입 변경: " + method.returnType());
                }
            } catch (ReflectiveOperationException | TypeNotPresentException e) {
                throw incompatible(owner + "." + name + descriptor, e);
            }
        }
        return name;
    }

    @Override
    public String mapFieldName(String owner, String name, String descriptor) {
        if (!owner.equals(map(owner))) {
            try {
                Class<?> field = targets.get(owner).getField(name).getType();
                if (!Type.getDescriptor(field).equals(mapDesc(descriptor))) {
                    throw new NoSuchFieldException("필드 타입 변경: " + field);
                }
            } catch (NoSuchFieldException e) {
                throw incompatible(owner + "." + name, e);
            }
        }
        return name;
    }

    private static BeanDefinitionStoreException incompatible(String member, Exception cause) {
        return new BeanDefinitionStoreException("Batch 6에서 호환되지 않는 Batch 5 API: " + member, cause);
    }
}
