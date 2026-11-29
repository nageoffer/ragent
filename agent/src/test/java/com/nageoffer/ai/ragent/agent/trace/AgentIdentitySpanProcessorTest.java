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

package com.nageoffer.ai.ragent.agent.trace;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rag 与 infra-ai 建的节点不写身份，靠启动时从父节点抄；Langfuse 按会话过滤时只认每个节点自己的值
 */
class AgentIdentitySpanProcessorTest {

    private final List<SpanData> exported = Collections.synchronizedList(new ArrayList<>());
    private final SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
            .addSpanProcessor(new AgentIdentitySpanProcessor())
            .addSpanProcessor(SimpleSpanProcessor.create(new CollectingSpanExporter(exported)))
            .build();

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    @Test
    void shouldCopyIdentityDownToGrandchildren() {
        Span tool = tracerProvider.get("agent").spanBuilder("execute_tool search_knowledge")
                .setAttribute(AgentTraceAttributes.USER_ID, "u-1001")
                .setAttribute(AgentTraceAttributes.SESSION_ID, "c-2002")
                .setAttribute(RagentAttributes.TASK_ID, "t-3003")
                .startSpan();
        try (Scope ignoredTool = tool.makeCurrent()) {
            Span stage = tracerProvider.get("rag").spanBuilder("query_rewrite").startSpan();
            try (Scope ignoredStage = stage.makeCurrent()) {
                tracerProvider.get("infra").spanBuilder("chat qwen-flash").startSpan().end();
            } finally {
                stage.end();
            }
        } finally {
            tool.end();
        }

        for (String name : List.of("query_rewrite", "chat qwen-flash")) {
            SpanData span = span(name);
            assertThat(span.getAttributes().get(AgentTraceAttributes.USER_ID)).as(name).isEqualTo("u-1001");
            assertThat(span.getAttributes().get(AgentTraceAttributes.SESSION_ID)).as(name).isEqualTo("c-2002");
            assertThat(span.getAttributes().get(RagentAttributes.TASK_ID)).as(name).isEqualTo("t-3003");
        }
    }

    /**
     * 节点自己写了的不覆盖，父节点缺的项不补空串
     */
    @Test
    void shouldKeepOwnValueAndSkipMissingOnes() {
        Span parent = tracerProvider.get("agent").spanBuilder("invoke_agent")
                .setAttribute(AgentTraceAttributes.USER_ID, "u-1001")
                .startSpan();
        try (Scope ignored = parent.makeCurrent()) {
            tracerProvider.get("agent").spanBuilder("memory_judge")
                    .setAttribute(AgentTraceAttributes.USER_ID, "u-own")
                    .startSpan().end();
        } finally {
            parent.end();
        }

        SpanData child = span("memory_judge");
        assertThat(child.getAttributes().get(AgentTraceAttributes.USER_ID)).isEqualTo("u-own");
        assertThat(child.getAttributes().get(AgentTraceAttributes.SESSION_ID)).isNull();
        assertThat(child.getAttributes().get(RagentAttributes.TASK_ID)).isNull();
    }

    private SpanData span(String name) {
        return exported.stream().filter(data -> data.getName().equals(name)).findFirst().orElseThrow();
    }
}
