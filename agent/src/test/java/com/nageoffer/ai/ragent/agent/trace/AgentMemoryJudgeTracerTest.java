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

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.Model;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 记忆 Judge 不经过中间件链：主动整理挂在工具体下，后台学习没有父节点、自成一条 trace，两者都带发言人的身份与用量，不记正文
 */
class AgentMemoryJudgeTracerTest {

    private static final String MODEL = "deepseek-flash";

    private final List<SpanData> exported = Collections.synchronizedList(new ArrayList<>());

    private SdkTracerProvider tracerProvider;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(new AgentIdentitySpanProcessor())
                .addSpanProcessor(SimpleSpanProcessor.create(new CollectingSpanExporter(exported)))
                .build();
        GlobalOpenTelemetry.set(OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build());
    }

    @AfterEach
    void tearDown() {
        AgentMemoryJudgeTracer.configure(false);
        tracerProvider.close();
        GlobalOpenTelemetry.resetForTest();
    }

    /**
     * 调度线程上可能还挂着上一轮的根，后台学习不认它
     */
    @Test
    void shouldStartOwnTraceForBackgroundJudge() {
        AgentMemoryJudgeTracer.configure(true);
        ChatResponse response = response();
        Span previousRound = tracerProvider.get("test").spanBuilder("invoke_agent").startSpan();
        try (Scope ignored = previousRound.makeCurrent()) {
            assertThat(AgentMemoryJudgeTracer.trace(RagentAttributes.PURPOSE_MEMORY_JUDGE_BACKGROUND, "u-1001", "c-2002",
                    chatModel(), () -> response)).isSameAs(response);
        } finally {
            previousRound.end();
        }

        SpanData judge = judgeSpan();
        assertThat(judge.getParentSpanContext().isValid()).as("后台学习没有父节点").isFalse();
        assertThat(judge.getAttributes().get(AgentTraceAttributes.OBSERVATION_TYPE))
                .isEqualTo(AgentTraceAttributes.TYPE_GENERATION);
        assertThat(judge.getAttributes().get(RagentAttributes.GENERATION_PURPOSE)).isEqualTo("memory_judge_background");
        assertThat(judge.getAttributes().get(GenAiAttributes.REQUEST_MODEL)).isEqualTo(MODEL);
        assertThat(judge.getAttributes().get(AgentTraceAttributes.USER_ID)).isEqualTo("u-1001");
        assertThat(judge.getAttributes().get(AgentTraceAttributes.SESSION_ID)).isEqualTo("c-2002");
        assertThat(judge.getAttributes().get(AgentTraceAttributes.USAGE_DETAILS))
                .isEqualTo("{\"input\":800,\"input_cached_tokens\":200,\"output\":50,\"total\":1050}");
        assertThat(judge.getAttributes().get(RagentAttributes.CONTRACT_VERSION)).as("自成一条 trace 的根要带契约版本")
                .isEqualTo(RagentAttributes.CONTRACT_VERSION_VALUE);
        assertThat(judge.getAttributes().get(AgentTraceAttributes.OBSERVATION_INPUT)).isNull();
        assertThat(judge.getAttributes().get(AgentTraceAttributes.OBSERVATION_OUTPUT)).isNull();
    }

    @Test
    void shouldNestFlushJudgeUnderCurrentToolSpan() {
        AgentMemoryJudgeTracer.configure(true);
        Span tool = tracerProvider.get("test").spanBuilder("execute_tool flush_memory")
                .setAttribute(AgentTraceAttributes.USER_ID, "u-tool")
                .setAttribute(AgentTraceAttributes.SESSION_ID, "c-tool")
                .startSpan();
        try (Scope ignored = tool.makeCurrent()) {
            AgentMemoryJudgeTracer.trace(RagentAttributes.PURPOSE_MEMORY_JUDGE_FLUSH, "u-1001", "c-2002",
                    chatModel(), this::response);
        } finally {
            tool.end();
        }

        assertThat(judgeSpan().getParentSpanId()).isEqualTo(tool.getSpanContext().getSpanId());
        assertThat(judgeSpan().getAttributes().get(RagentAttributes.GENERATION_PURPOSE)).isEqualTo("memory_judge_flush");
        assertThat(judgeSpan().getAttributes().get(RagentAttributes.CONTRACT_VERSION)).as("非根节点不写契约版本").isNull();
        assertThat(judgeSpan().getAttributes().get(AgentTraceAttributes.USER_ID)).as("身份从工具节点抄").isEqualTo("u-tool");
        assertThat(judgeSpan().getAttributes().get(AgentTraceAttributes.SESSION_ID)).isEqualTo("c-tool");
    }

    /**
     * 追踪没装配时照常调用，不建 span
     */
    @Test
    void shouldPassThroughWhenTracingIsOff() {
        ChatResponse response = response();

        assertThat(AgentMemoryJudgeTracer.trace(RagentAttributes.PURPOSE_MEMORY_JUDGE_BACKGROUND, "u-1001", "c-2002",
                chatModel(), () -> response)).isSameAs(response);

        assertThat(exported).isEmpty();
    }

    @Test
    void shouldEndWithErrorWhenJudgeFails() {
        AgentMemoryJudgeTracer.configure(true);
        IllegalStateException failure = new IllegalStateException("长期记忆裁决返回为空");

        assertThatThrownBy(() -> AgentMemoryJudgeTracer.trace(RagentAttributes.PURPOSE_MEMORY_JUDGE_BACKGROUND,
                "u-1001", "c-2002", chatModel(), () -> {
                    throw failure;
                })).isSameAs(failure);

        assertThat(judgeSpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(judgeSpan().getStatus().getDescription()).as("上游异常消息可能带错误体，不进描述").isEmpty();
        assertThat(judgeSpan().getAttributes().get(AgentTraceAttributes.USAGE_DETAILS)).isNull();
    }

    private SpanData judgeSpan() {
        return exported.stream().filter(span -> span.getName().equals("memory_judge")).findFirst().orElseThrow();
    }

    private ChatResponse response() {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text("{\"memories\":[]}").build()))
                .usage(ChatUsage.builder().inputTokens(1000).outputTokens(50).cachedTokens(200).build())
                .build();
    }

    private static Model chatModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn(MODEL);
        return model;
    }
}
