/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.ItemReader;
import org.springframework.batch.infrastructure.item.ItemStream;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.item.ItemStreamWriter;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;

import java.beans.PropertyEditorSupport;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 원본 객체와 Batch 6 위임체 사이에서 공개 콜백만 연결합니다. 각 로더의 타입을 혼용하지 않습니다. */
final class Batch5Callbacks {
    private final Map<Class<?>, Class<?>> roles = new HashMap<>();
    private final Map<Method, Method> calls = new HashMap<>();
    private final Class<?> context5;
    private final Class<?> chunk5;
    private final Class<?> step5;
    private final Class<?> job5;
    private final Class<?> instance5;
    private final Class<?> parameters5;
    private final Class<?> parameter5;

    Batch5Callbacks(OriginalBatch5Loader loader, ConfigurableBeanFactory factory) throws ReflectiveOperationException {
        context5 = loader.loadClass("org.springframework.batch.item.ExecutionContext");
        chunk5 = loader.loadClass("org.springframework.batch.item.Chunk");
        step5 = loader.loadClass("org.springframework.batch.core.StepExecution");
        job5 = loader.loadClass("org.springframework.batch.core.JobExecution");
        instance5 = loader.loadClass("org.springframework.batch.core.JobInstance");
        parameters5 = loader.loadClass("org.springframework.batch.core.JobParameters");
        parameter5 = loader.loadClass("org.springframework.batch.core.JobParameter");
        var types = Map.of(ExecutionContext.class, context5, Chunk.class, chunk5, StepExecution.class, step5);
        for (Class<?> current : List.of(ItemReader.class, ItemWriter.class, ItemStream.class, ItemStreamReader.class,
                ItemStreamWriter.class, ItemProcessor.class, StepExecutionListener.class)) {
            Class<?> old = loader.loadClass(current.getName().replace(".infrastructure.item.", ".item.")
                    .replace(".core.listener.", ".core."));
            roles.put(old, current);
            for (Method method : current.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    params[i] = types.getOrDefault(params[i], params[i]);
                }
                Method legacy = old.getMethod(method.getName(), params);
                calls.put(method, legacy);
                calls.put(legacy, method);
            }
        }
        // XML의 생성자·속성에 주입하는 Batch 6 위임체도 원본 빈이 선언한 타입으로 제공합니다.
        factory.addPropertyEditorRegistrar(registry -> roles.forEach((old, current) ->
                registry.registerCustomEditor(old, new PropertyEditorSupport() {
                    @Override public void setValue(Object value) {
                        super.setValue(current.isInstance(value) ? proxy(value, old) : value);
                    }
                })));
    }

    Class<?>[] interfaces(Class<?> bean) {
        Class<?>[] interfaces = roles.entrySet().stream().filter(entry -> entry.getKey().isAssignableFrom(bean))
                .map(Map.Entry::getValue).toArray(Class<?>[]::new);
        if (interfaces.length == 0) {
            throw new BeanDefinitionStoreException("지원하지 않는 Batch 5 사용자 빈 계약: " + bean.getName());
        }
        return interfaces;
    }

    Object proxy(Object target, Class<?>... interfaces) {
        var policy = target.getClass().getClassLoader() instanceof OriginalBatch5Loader
                ? new Batch5SignerPolicy(target.getClass()) : null;
        return Proxy.newProxyInstance(interfaces[0].getClassLoader(), interfaces, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> target.toString();
                };
            }
            // 거부된 실행도 이미 열려 있던 스트림의 정리는 허용합니다.
            if (policy != null && !method.getName().equals("close")) {
                policy.check(method.getName());
            }
            Method call = calls.get(method);
            try {
                if (args == null || method.getName().equals("process")) {
                    return call.invoke(target, args);
                }
                Object value = args[0];
                if (value instanceof StepExecution step) {
                    return notifyStep(target, call, step);
                }
                if (value instanceof Chunk<?> || chunk5.isInstance(value)) {
                    return call.invoke(target, copyChunk(value, call.getParameterTypes()[0]));
                }
                if (value instanceof ExecutionContext || context5.isInstance(value)) {
                    Object copy = call.getParameterTypes()[0].getConstructor(Map.class).newInstance(entries(value));
                    Object result = call.invoke(target, copy);
                    // 예외 시 중간 위치를 반영하지 않습니다.
                    sync(value, copy);
                    return result;
                }
                throw new IllegalArgumentException("지원하지 않는 Batch 5 콜백: " + method);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    private static Object copyChunk(Object source, Class<?> target) throws ReflectiveOperationException {
        Class<?> type = source.getClass();
        if (!((List<?>) type.getMethod("getSkips").invoke(source)).isEmpty()
                || !((List<?>) type.getMethod("getErrors").invoke(source)).isEmpty()) {
            throw new IllegalArgumentException("건너뛴 항목이나 오류가 포함된 청크는 자동 전환할 수 없습니다.");
        }
        Object copy = target.getConstructor(List.class).newInstance(type.getMethod("getItems").invoke(source));
        if ((boolean) type.getMethod("isEnd").invoke(source)) {
            target.getMethod("setEnd").invoke(copy);
        }
        target.getMethod("setBusy", boolean.class).invoke(copy, type.getMethod("isBusy").invoke(source));
        target.getMethod("setUserData", Object.class).invoke(copy, type.getMethod("getUserData").invoke(source));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> entries(Object context) throws ReflectiveOperationException {
        return context instanceof ExecutionContext current ? current.toMap()
                : (Map<String, Object>) context5.getMethod("toMap").invoke(context);
    }

    private void sync(Object destination, Object source) throws ReflectiveOperationException {
        var original = entries(destination);
        var updated = entries(source);
        Method put = destination.getClass().getMethod("put", String.class, Object.class);
        for (String key : original.keySet()) {
            if (!updated.containsKey(key)) {
                put.invoke(destination, key, null);
            }
        }
        for (var entry : updated.entrySet()) {
            if (original.get(entry.getKey()) != entry.getValue()) {
                put.invoke(destination, entry.getKey(), entry.getValue());
            }
        }
    }

    private Object notifyStep(Object target, Method method, StepExecution step) throws ReflectiveOperationException {
        var job = step.getJobExecution();
        var instance = job.getJobInstance();
        var parameters = new HashMap<String, Object>();
        var parameter = parameter5.getConstructor(Object.class, Class.class, boolean.class);
        for (var p : job.getJobParameters()) {
            parameters.put(p.name(), parameter.newInstance(p.value(), p.type(), p.identifying()));
        }
        Object originalJob = job5.getConstructor(instance5, Long.class, parameters5).newInstance(
                instance5.getConstructor(Long.class, String.class).newInstance(instance.getId(), instance.getJobName()),
                job.getId(), parameters5.getConstructor(Map.class).newInstance(parameters));
        Object originalStep = step5.getConstructor(String.class, job5, Long.class)
                .newInstance(step.getStepName(), originalJob, step.getId());
        BeanUtils.copyProperties(job, originalJob, "executionContext", "jobInstance");
        BeanUtils.copyProperties(step, originalStep, "executionContext");
        Object stepState = step5.getMethod("getExecutionContext").invoke(originalStep);
        Object jobState = job5.getMethod("getExecutionContext").invoke(originalJob);
        sync(stepState, step.getExecutionContext());
        sync(jobState, job.getExecutionContext());
        Object result = method.invoke(target, originalStep);
        sync(step.getExecutionContext(), stepState);
        sync(job.getExecutionContext(), jobState);
        if ((boolean) step5.getMethod("isTerminateOnly").invoke(originalStep)) {
            step.setTerminateOnly();
        }
        return result;
    }
}
