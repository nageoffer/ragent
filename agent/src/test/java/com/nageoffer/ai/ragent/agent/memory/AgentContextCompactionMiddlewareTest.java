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

package com.nageoffer.ai.ragent.agent.memory;

import com.nageoffer.ai.ragent.agent.dao.mapper.AgentContextCompactionMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证用户轮开头的裁剪与摘要选择，以及状态和上行消息的一致性
 */
class AgentContextCompactionMiddlewareTest {

    private static final String SEARCH = "search_knowledge";

    private AgentMemoryProperties memoryProperties;
    private AgentContextTrimmer trimmer;
    private AgentConversationSummarizer summarizer;
    private AgentContextCompactionMiddleware middleware;

    @BeforeEach
    void setUp() {
        memoryProperties = new AgentMemoryProperties();
        memoryProperties.setContextWindowChars(8_000);
        trimmer = new AgentContextTrimmer(memoryProperties);
        summarizer = mock(AgentConversationSummarizer.class);
        AgentContextCompactor compactor = new AgentContextCompactor(
                summarizer, memoryProperties, mock(AgentContextCompactionMapper.class));
        middleware = new AgentContextCompactionMiddleware(trimmer, compactor, memoryProperties);
    }

    @Test
    void shouldSkipSummaryWhenTrimmingAloneRestoresTrimWatermark() {
        List<Msg> messages = new ArrayList<>();
        Msg firstQuestion = userMessage("想买一台平板");
        messages.add(firstQuestion);
        messages.add(assistantMessage("需要对比哪些型号？"));
        messages.add(userMessage("帮我对比这两款"));
        Msg oldResult = addCycle(messages, "old-kb", "知识片段".repeat(900));
        Msg recentOne = addCycle(messages, "recent-one", "近况".repeat(40));
        Msg recentTwo = addCycle(messages, "recent-two", "近况".repeat(40));
        messages.add(assistantMessage("对比结果".repeat(700)));
        Msg currentTurn = userMessage("选第二款");
        messages.add(currentTurn);

        List<Msg> sent = reasonWithSystemPrefix(messages);

        verifyNoInteractions(summarizer);
        assertThat(sent).hasSize(messages.size() + 1);
        assertThat(sent.get(1)).isSameAs(firstQuestion);
        assertThat(sent.get(5)).isNotSameAs(oldResult);
        assertThat(AgentContextTrimmer.isEvicted(sent.get(5).getContentBlocks(ToolResultBlock.class).get(0))).isTrue();
        assertThat(sent.get(7)).isSameAs(recentOne);
        assertThat(sent.get(9)).isSameAs(recentTwo);
        assertThat(sent.get(11)).isSameAs(currentTurn);
        assertThat(AgentContextChars.total(sent.subList(1, sent.size())))
                .isLessThanOrEqualTo(memoryProperties.resolveTrimTriggerChars());
    }

    @Test
    void shouldSummarizeOriginalHistoryAndTrimOnlyTheRetainedTail() {
        List<Msg> stateMessages = new ArrayList<>();
        stateMessages.add(userMessage("早期提问"));
        addCycle(stateMessages, "early-kb", "早期资料".repeat(250));
        stateMessages.add(assistantMessage("早期解答".repeat(900)));
        List<Msg> originalHistory = List.copyOf(stateMessages);
        when(summarizer.summarize(eq(originalHistory), isNull(), any())).thenReturn("## 用户诉求\n对比两款平板配置");

        stateMessages.add(userMessage("上一轮多步检索"));
        addCycle(stateMessages, "retained-old", "知识片段".repeat(250));
        Msg recentOne = addCycle(stateMessages, "recent-one", "知识片段".repeat(250));
        Msg recentTwo = addCycle(stateMessages, "recent-two", "知识片段".repeat(250));
        stateMessages.add(assistantMessage("上一轮结论"));
        Msg currentTurn = userMessage("现在帮我下单");
        stateMessages.add(currentTurn);

        List<Msg> sent = reasonWithSystemPrefix(stateMessages);

        verify(summarizer).summarize(eq(originalHistory), isNull(), any());
        assertThat(sent.get(1).getName()).isEqualTo("__compaction_summary__");
        ToolResultBlock oldRetainedBlock = sent.get(4).getContentBlocks(ToolResultBlock.class).get(0);
        assertThat(AgentContextTrimmer.isEvicted(oldRetainedBlock)).isTrue();
        assertThat(sent.get(6)).isSameAs(recentOne);
        assertThat(sent.get(8)).isSameAs(recentTwo);
        assertThat(sent.get(10)).isSameAs(currentTurn);
    }

    private List<Msg> reasonWithSystemPrefix(List<Msg> stateMessages) {
        assertThat(AgentContextChars.total(stateMessages)).isGreaterThan(memoryProperties.resolveCompactTriggerChars());

        Msg system = Msg.builder().name("system").role(MsgRole.SYSTEM).textContent("你是客服助手").build();
        List<Msg> upstream = new ArrayList<>(stateMessages.size() + 1);
        upstream.add(system);
        upstream.addAll(stateMessages);
        RuntimeContext runtimeContext = RuntimeContext.builder().userId("u-1").sessionId("s-1").build();
        AgentState state = AgentState.builder().userId("u-1").sessionId("s-1").context(stateMessages).build();
        runtimeContext.setAgentState(state);

        AtomicReference<ReasoningInput> passed = new AtomicReference<>();
        middleware.onReasoning(null, runtimeContext, new ReasoningInput(upstream, null, null), next -> {
            passed.set(next);
            return Flux.empty();
        }).blockLast();

        List<Msg> sent = passed.get().messages();
        assertThat(sent.get(0)).isSameAs(system);
        assertThat(sent).hasSize(state.contextMutable().size() + 1);
        for (int i = 0; i < state.contextMutable().size(); i++) {
            assertThat(sent.get(i + 1)).isSameAs(state.contextMutable().get(i));
        }
        assertThat(trimmer.trimInPlace(state.contextMutable())).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
        return sent;
    }

    private static Msg userMessage(String text) {
        return Msg.builder().name("user").role(MsgRole.USER).textContent(text).build();
    }

    private static Msg assistantMessage(String text) {
        return Msg.builder().name("assistant").role(MsgRole.ASSISTANT).textContent(text).build();
    }

    private static Msg addCycle(List<Msg> context, String id, String output) {
        context.add(Msg.builder().name("assistant").role(MsgRole.ASSISTANT)
                .content(ToolUseBlock.builder().id(id).name(SEARCH).input(Map.of("query", id)).build())
                .build());
        Msg result = Msg.builder().name("tool").role(MsgRole.TOOL)
                .content(ToolResultBlock.builder().id(id).name(SEARCH)
                        .output(TextBlock.builder().text(output).build())
                        .state(ToolResultState.SUCCESS).build())
                .build();
        context.add(result);
        return result;
    }
}
