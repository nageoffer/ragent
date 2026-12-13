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

import com.nageoffer.ai.ragent.agent.skill.SkillLoadTool;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AgentContextTrimmerTest {

    private static final String SEARCH = "search_knowledge";
    private static final String SEARCH_OUTPUT = "知识".repeat(200);
    private static final String RECENT_OUTPUT = "近况".repeat(40);

    private AgentMemoryProperties memoryProperties;
    private AgentContextTrimmer trimmer;

    @BeforeEach
    void setUp() {
        memoryProperties = new AgentMemoryProperties();
        memoryProperties.setContextWindowChars(8_000);
        trimmer = new AgentContextTrimmer(memoryProperties);
    }

    @Test
    void shouldDeferSmallReclaimUntilBatchOutweighsInvalidatedSuffix() {
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("历史".repeat(1_600)));
        Msg oldest = addCycle(context, "oldest", SEARCH, "知识".repeat(350));
        addCycle(context, "recent-a", "query_order", RECENT_OUTPUT);
        addCycle(context, "recent-b", "query_order", RECENT_OUTPUT);
        context.add(userMessage("继续查询"));
        List<Msg> firstSnapshot = List.copyOf(context);
        int firstBeforeChars = AgentContextChars.total(context);

        assertThat(firstBeforeChars)
                .isGreaterThan(memoryProperties.resolveTrimTriggerChars())
                .isLessThanOrEqualTo(memoryProperties.resolveCompactTriggerChars());
        assertThat(trimmer.trimInPlace(context)).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
        assertThat(context).containsExactlyElementsOf(firstSnapshot);

        Msg secondKnowledge = addCycle(context, "second-kb", SEARCH, "知识".repeat(600));
        Msg recentOne = addCycle(context, "newest-a", "query_order", RECENT_OUTPUT);
        Msg recentTwo = addCycle(context, "newest-b", "query_order", RECENT_OUTPUT);
        context.add(userMessage("再查一次"));
        List<Msg> secondSnapshot = List.copyOf(context);
        int secondBeforeChars = AgentContextChars.total(context);

        AgentContextTrimmer.TrimResult batch = trimmer.trimInPlace(context);

        assertThat(secondBeforeChars).isLessThanOrEqualTo(memoryProperties.resolveCompactTriggerChars());
        assertThat(batch.changed()).isTrue();
        assertThat(batch.reclaimedChars()).isPositive();
        assertThat(batch.reclaimedChars()).isEqualTo(secondBeforeChars - AgentContextChars.total(context));
        assertThat(batch.replacements()).containsOnlyKeys(oldest, secondKnowledge);
        Msg oldestPlaceholder = batch.replacements().get(oldest);
        Msg secondPlaceholder = batch.replacements().get(secondKnowledge);
        assertThat(context).hasSize(secondSnapshot.size());
        assertThat(context.get(1)).isSameAs(secondSnapshot.get(1));
        assertThat(context.get(2)).isSameAs(oldestPlaceholder);
        assertThat(context.get(9)).isSameAs(secondPlaceholder);
        assertThat(context.get(11)).isSameAs(recentOne);
        assertThat(context.get(13)).isSameAs(recentTwo);
        ToolResultBlock trimmed = resultBlock(oldestPlaceholder);
        ToolResultBlock original = resultBlock(oldest);
        assertThat(AgentContextTrimmer.isEvicted(trimmed)).isTrue();
        assertThat(AgentContextTrimmer.isEvicted(resultBlock(secondPlaceholder))).isTrue();
        assertThat(trimmed.getId()).isEqualTo(original.getId());
        assertThat(trimmed.getName()).isEqualTo(original.getName());
        assertThat(trimmed.getState()).isEqualTo(original.getState());
        assertThat(trimmed.getMetadata()).isEqualTo(original.getMetadata());
        assertThat(trimmer.trimInPlace(context)).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
    }

    @Test
    void shouldTrimEligibleRetainedResultsImmediatelyAfterCompact() {
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("系统自动生成的历史对话摘要"));
        Msg oldestRetained = addCycle(context, "retained-old", SEARCH, SEARCH_OUTPUT);
        Msg recentOne = addCycle(context, "recent-one", SEARCH, SEARCH_OUTPUT);
        Msg recentTwo = addCycle(context, "recent-two", SEARCH, SEARCH_OUTPUT);
        context.add(userMessage("压缩后首轮提问"));

        assertThat(AgentContextChars.total(context)).isLessThan(memoryProperties.resolveTrimTriggerChars());
        AgentContextTrimmer.TrimResult result = trimmer.trimAfterCompact(context);

        assertThat(result.changed()).isTrue();
        assertThat(result.replacements()).containsOnlyKeys(oldestRetained);
        assertThat(AgentContextTrimmer.isEvicted(resultBlock(context.get(2)))).isTrue();
        assertThat(context.get(4)).isSameAs(recentOne);
        assertThat(context.get(6)).isSameAs(recentTwo);
    }

    @Test
    void shouldTrimSmallReclaimImmediatelyAboveCompactTrigger() {
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("历史".repeat(2_600)));
        Msg oldest = addCycle(context, "oldest", SEARCH, SEARCH_OUTPUT);
        addCycle(context, "recent-one", SEARCH, SEARCH_OUTPUT);
        addCycle(context, "recent-two", SEARCH, SEARCH_OUTPUT);
        context.add(userMessage("继续查询"));

        assertThat(AgentContextChars.total(context)).isGreaterThan(memoryProperties.resolveCompactTriggerChars());
        AgentContextTrimmer.TrimResult result = trimmer.trimInPlace(context);

        assertThat(result.changed()).isTrue();
        assertThat(result.replacements()).containsOnlyKeys(oldest);
        assertThat(AgentContextTrimmer.isEvicted(resultBlock(context.get(2)))).isTrue();
    }

    @Test
    void shouldNeverEvictLoadSkillResultEvenWhenConfiguredEvictable() {
        memoryProperties.setEvictableTools(List.of(SEARCH, SkillLoadTool.TOOL_NAME));
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("历史".repeat(2_600)));
        addCycle(context, "skill-manual", SkillLoadTool.TOOL_NAME, "手册".repeat(600));
        addCycle(context, "recent-one", SEARCH, SEARCH_OUTPUT);
        addCycle(context, "recent-two", SEARCH, SEARCH_OUTPUT);
        context.add(userMessage("继续办理"));
        List<Msg> before = List.copyOf(context);

        assertThat(AgentContextChars.total(context)).isGreaterThan(memoryProperties.resolveCompactTriggerChars());
        assertThat(trimmer.trimInPlace(context)).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
        assertThat(context).containsExactlyElementsOf(before);
    }

    @Test
    void shouldLeaveContextUnchangedWhenAllResultsAreProtectedOrIneligible() {
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("历史".repeat(2_500)));
        context.add(Msg.builder().name("assistant").role(MsgRole.ASSISTANT)
                .content(List.of(toolUse("completed", SEARCH), toolUse("pending", SEARCH))).build());
        context.add(toolResult("completed", SEARCH, SEARCH_OUTPUT));
        addCycle(context, "non-evictable", "submit_order", SEARCH_OUTPUT);
        addCycle(context, "already-short", SEARCH, "无结果");
        addCycle(context, "recent-one", SEARCH, SEARCH_OUTPUT);
        addCycle(context, "recent-two", SEARCH, SEARCH_OUTPUT);
        context.add(userMessage("本轮查询"));
        addCycle(context, "current-turn", SEARCH, SEARCH_OUTPUT);
        List<Msg> before = List.copyOf(context);

        assertThat(AgentContextChars.total(context)).isGreaterThan(memoryProperties.resolveTrimTriggerChars());
        assertThat(trimmer.trimInPlace(context)).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
        assertThat(context).containsExactlyElementsOf(before);
    }

    @Test
    void shouldKeepEligibleResultsBelowTrimTrigger() {
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("查询知识库"));
        addCycle(context, "oldest", SEARCH, SEARCH_OUTPUT);
        addCycle(context, "recent-one", SEARCH, SEARCH_OUTPUT);
        addCycle(context, "recent-two", SEARCH, SEARCH_OUTPUT);
        context.add(userMessage("继续"));
        List<Msg> before = List.copyOf(context);

        assertThat(AgentContextChars.total(context)).isLessThan(memoryProperties.resolveTrimTriggerChars());
        assertThat(trimmer.trimInPlace(context)).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
        assertThat(context).containsExactlyElementsOf(before);
    }

    @Test
    void shouldReturnUnchangedForEmptyContext() {
        assertThat(trimmer.trimInPlace(new ArrayList<>())).isSameAs(AgentContextTrimmer.TrimResult.UNCHANGED);
    }

    @Test
    void shouldKeepEmptyInputInPlaceholderWhenToolUseHasNoInput() {
        String largeOutput = "知识".repeat(500);
        List<Msg> context = new ArrayList<>();
        context.add(userMessage("历史".repeat(1_800)));
        context.add(Msg.builder().name("assistant").role(MsgRole.ASSISTANT)
                .content(ToolUseBlock.builder().id("no-input").name(SEARCH).build()).build());
        Msg oldest = toolResult("no-input", SEARCH, largeOutput);
        context.add(oldest);
        addCycle(context, "recent-one", "query_order", RECENT_OUTPUT);
        addCycle(context, "recent-two", "query_order", RECENT_OUTPUT);
        context.add(userMessage("继续查询"));

        assertThat(AgentContextChars.total(context)).isLessThanOrEqualTo(memoryProperties.resolveCompactTriggerChars());
        AgentContextTrimmer.TrimResult result = trimmer.trimInPlace(context);

        assertThat(result.replacements()).containsOnlyKeys(oldest);
        String placeholder = ((TextBlock) resultBlock(context.get(2)).getOutput().get(0)).getText();
        assertThat(placeholder).isEqualTo("[历史工具结果已省略，原长 " + largeOutput.length() + " 字符，原入参 {}，需要时可重新调用]");
    }

    private static Msg userMessage(String text) {
        return Msg.builder().name("user").role(MsgRole.USER).textContent(text).build();
    }

    private static Msg addCycle(List<Msg> context, String id, String toolName, String output) {
        context.add(Msg.builder().name("assistant").role(MsgRole.ASSISTANT)
                .content(toolUse(id, toolName)).build());
        Msg result = toolResult(id, toolName, output);
        context.add(result);
        return result;
    }

    private static ToolUseBlock toolUse(String id, String toolName) {
        return ToolUseBlock.builder().id(id).name(toolName).input(Map.of("query", id)).build();
    }

    private static Msg toolResult(String id, String toolName, String output) {
        return Msg.builder().name("tool").role(MsgRole.TOOL)
                .content(ToolResultBlock.builder().id(id).name(toolName)
                        .output(TextBlock.builder().text(output).build())
                        .state(ToolResultState.SUCCESS).metadata(Map.of("source", "test-knowledge"))
                        .build())
                .build();
    }

    private static ToolResultBlock resultBlock(Msg message) {
        return message.getContentBlocks(ToolResultBlock.class).get(0);
    }
}
