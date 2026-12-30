/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.springframework.beans.MutablePropertyValues;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.config.ConstructorArgumentValues;
import org.springframework.beans.factory.support.AbstractBeanDefinition;

import java.lang.reflect.Proxy;

/** 사용자 빈의 속성과 초기화·종료 콜백은 Spring에 맡기고 외부에는 Batch 6 인터페이스만 제공합니다. */
final class OriginalBatch5Factory implements FactoryBean<Object> {
    private final Object proxy;

    OriginalBatch5Factory(Batch5Callbacks callbacks, Object original, Class<?>[] roles) {
        proxy = callbacks.proxy(original, roles);
    }

    @SuppressWarnings("deprecation") // 스텝이 열리기 전에도 Spring이 리스너를 포함한 모든 타입을 조회합니다.
    static void wrap(AbstractBeanDefinition bean, Class<?> type, Batch5Callbacks callbacks) {
        Class<?>[] roles = callbacks.interfaces(type);
        var original = bean.cloneBeanDefinition();
        original.setBeanClass(type);
        original.setScope("");
        bean.setBeanClass(OriginalBatch5Factory.class);
        bean.setAttribute(OBJECT_TYPE_ATTRIBUTE, Proxy.getProxyClass(roles[0].getClassLoader(), roles));
        bean.setParentName(null);
        bean.setInitMethodName(null);
        bean.setDestroyMethodName(null);
        bean.setPropertyValues(new MutablePropertyValues());
        var args = new ConstructorArgumentValues();
        args.addIndexedArgumentValue(0, callbacks);
        args.addIndexedArgumentValue(1, original);
        args.addIndexedArgumentValue(2, roles);
        bean.setConstructorArgumentValues(args);
    }

    @Override public Object getObject() {
        return proxy;
    }

    @Override public Class<?> getObjectType() {
        return proxy.getClass();
    }
}
