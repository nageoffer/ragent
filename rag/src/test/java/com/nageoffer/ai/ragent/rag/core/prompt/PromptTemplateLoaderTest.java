/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.core.prompt;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PromptTemplateLoaderTest {

    private static final String TEMPLATE = "prompt/user-question-rewrite.st";

    /**
     * 线程上下文类加载器看不到模板时仍能读到：fat JAR 下由 ForkJoinPool.commonPool 派生的线程，
     * 上下文类加载器是系统类加载器，看不到嵌套 jar 里的模板
     */
    @Test
    void loadsTemplateWhenContextClassLoaderCannotSeeIt() throws Exception {
        AtomicReference<Boolean> visibleToContext = new AtomicReference<>();
        AtomicReference<String> content = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (URLClassLoader blind = new URLClassLoader(new URL[0], null)) {
            Thread thread = new Thread(() -> {
                try {
                    // 前提：按线程上下文类加载器解析时读不到，修复前的写法在这里会抛「路径不存在」
                    visibleToContext.set(new DefaultResourceLoader().getResource("classpath:" + TEMPLATE).exists());
                    content.set(new PromptTemplateLoader().load(TEMPLATE));
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            thread.setContextClassLoader(blind);
            thread.start();
            thread.join();
        }
        assertNull(failure.get());
        assertFalse(visibleToContext.get());
        assertFalse(content.get().isBlank());
    }

    @Test
    void acceptsClasspathPrefix() {
        assertFalse(new PromptTemplateLoader().load("classpath:" + TEMPLATE).isBlank());
    }

    @Test
    void reportsMissingTemplate() {
        assertThrows(IllegalStateException.class, () -> new PromptTemplateLoader().load("prompt/no-such-template.st"));
    }
}
