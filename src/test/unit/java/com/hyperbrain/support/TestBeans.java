package com.hyperbrain.support;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Stand-ins for what the container would inject. */
public final class TestBeans {

    private TestBeans() {
    }

    /** A provider over the given instances, in order; possibly none. */
    @SafeVarargs
    public static <T> ObjectProvider<T> providerOf(Class<T> type, T... instances) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        for (int i = 0; i < instances.length; i++) {
            beans.addBean(type.getSimpleName() + i, instances[i]);
        }
        return beans.getBeanProvider(type);
    }
}
