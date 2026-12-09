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

package com.nageoffer.ai.ragent.rag.service.impl;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nageoffer.ai.ragent.audit.support.BizChangeLogContext;
import com.nageoffer.ai.ragent.rag.config.OrchestrationProperties;
import com.nageoffer.ai.ragent.rag.controller.vo.AgentPromptConfigVO;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptCacheManager;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptResolver;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptSlot;
import com.nageoffer.ai.ragent.rag.dao.entity.AgentProfileDO;
import com.nageoffer.ai.ragent.rag.dao.mapper.AgentProfileMapper;
import com.nageoffer.ai.ragent.rag.dao.mapper.AgentPromptMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentProfileAdminServiceImplTest {

    private static final String KNOWLEDGE_TOOL_HINT =
            "告诉主 Agent 什么时候查知识库、如何提问，以及如何根据返回的资料原文作答；资料不够时能不能用通用知识补答，写在「Agent人设」里";
    private static final String KB_ANSWER_HINT =
            "WorkFlow 查到资料后，默认用这段提示词生成答案；整轮检索筛选后只剩一个适用的知识库意图、且它配了专用模板时，改用该意图的模板";

    private final AgentProfileMapper profileMapper = mock(AgentProfileMapper.class);
    private final AgentPromptCacheManager cacheManager = mock(AgentPromptCacheManager.class);
    private final AgentPromptResolver promptResolver = mock(AgentPromptResolver.class);
    private final OrchestrationProperties orchestration = new OrchestrationProperties();
    private final AgentProfileAdminServiceImpl service = new AgentProfileAdminServiceImpl(profileMapper,
            mock(AgentPromptMapper.class), promptResolver, cacheManager,
            orchestration, mock(BizChangeLogContext.class));

    @BeforeAll
    static void initLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), AgentProfileDO.class);
    }

    /**
     * 激活只写 active 一列：读出的整行若原样写回，会把并发刚保存的名称、描述改回旧值
     */
    @Test
    void activateWritesOnlyActiveFlag() {
        when(profileMapper.selectById("agent-b")).thenReturn(AgentProfileDO.builder()
                .id("agent-b").name("读出时的旧名称").description("读出时的旧描述").builtin(0).active(0).build());

        service.activate("agent-b");

        ArgumentCaptor<AgentProfileDO> written = ArgumentCaptor.forClass(AgentProfileDO.class);
        verify(profileMapper).updateById(written.capture());
        assertThat(written.getValue()).usingRecursiveComparison()
                .isEqualTo(AgentProfileDO.builder().id("agent-b").active(1).build());
        verify(cacheManager).clearCache();
    }

    /**
     * Agent 下知识库工具声明生效；KB_ANSWER 列出并标为不生效，原因里指明改哪两个槽位，已填内容照常可见
     */
    @Test
    void listsKnowledgeSlotsUnderAgent() {
        when(profileMapper.selectById("agent-b")).thenReturn(AgentProfileDO.builder().id("agent-b").builtin(0).build());
        when(promptResolver.loadOwnPrompts("agent-b")).thenReturn(Map.of(AgentPromptSlot.KB_ANSWER.name(), "旧的合成要求"));
        orchestration.setType("agent");

        AgentPromptConfigVO config = service.loadPrompts("agent-b");

        assertThat(config.getSlots()).hasSize(AgentPromptSlot.values().length);
        AgentPromptConfigVO.Slot toolDescription = findSlot(config, AgentPromptSlot.KNOWLEDGE_TOOL_DESCRIPTION);
        assertThat(toolDescription.getDisplayName()).isEqualTo("知识库工具声明");
        assertThat(toolDescription.getEffective()).isTrue();
        assertThat(toolDescription.getInactiveReason()).isNull();
        assertThat(toolDescription.getEditorHint()).isEqualTo(KNOWLEDGE_TOOL_HINT);

        AgentPromptConfigVO.Slot kbAnswer = findSlot(config, AgentPromptSlot.KB_ANSWER);
        assertThat(kbAnswer.getDisplayName()).isEqualTo("知识库应答");
        assertThat(kbAnswer.getEffective()).isFalse();
        assertThat(kbAnswer.getInactiveReason()).contains("「知识库工具声明」", "「Agent人设」");
        assertThat(kbAnswer.getEditorHint()).isEqualTo(KB_ANSWER_HINT);
        assertThat(kbAnswer.getContent()).isEqualTo("旧的合成要求");
    }

    /**
     * WorkFlow 下名称与写法提醒不变，生效状态与 Agent 相反
     */
    @Test
    void listsKnowledgeSlotsUnderWorkflow() {
        when(profileMapper.selectById("agent-b")).thenReturn(AgentProfileDO.builder().id("agent-b").builtin(0).build());
        when(promptResolver.loadOwnPrompts("agent-b")).thenReturn(Map.of());
        orchestration.setType("workflow");

        AgentPromptConfigVO config = service.loadPrompts("agent-b");

        AgentPromptConfigVO.Slot toolDescription = findSlot(config, AgentPromptSlot.KNOWLEDGE_TOOL_DESCRIPTION);
        assertThat(toolDescription.getDisplayName()).isEqualTo("知识库工具声明");
        assertThat(toolDescription.getEffective()).isFalse();
        assertThat(toolDescription.getInactiveReason()).isEqualTo("WorkFlow 模式不注册原生知识库工具");
        assertThat(toolDescription.getEditorHint()).isEqualTo(KNOWLEDGE_TOOL_HINT);

        AgentPromptConfigVO.Slot kbAnswer = findSlot(config, AgentPromptSlot.KB_ANSWER);
        assertThat(kbAnswer.getDisplayName()).isEqualTo("知识库应答");
        assertThat(kbAnswer.getEffective()).isTrue();
        assertThat(kbAnswer.getInactiveReason()).isNull();
        assertThat(kbAnswer.getEditorHint()).isEqualTo(KB_ANSWER_HINT);
    }

    private static AgentPromptConfigVO.Slot findSlot(AgentPromptConfigVO config, AgentPromptSlot target) {
        return config.getSlots().stream()
                .filter(slot -> target.name().equals(slot.getSlotKey()))
                .findFirst().orElseThrow();
    }
}
