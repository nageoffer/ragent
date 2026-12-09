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

package com.nageoffer.ai.ragent.agent.skill;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 技能常驻（agent.skill.resident）时接在人设末尾的手册段，人设原文不动
 * 按需加载时原样返回人设，不读注册表
 */
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class ResidentSkillPrompt {

    /**
     * 手册段的开头，测评按它核对对照组的模型输入；开头一句说明已加载，模型不再按人设去找 load_skill
     */
    public static final String HEADER = """
            # 已加载的技能手册

            以下技能手册已全部加载，技能解锁的工具都已可用，不需要也无法再加载；当前任务符合某份手册的适用条件时，按该手册处理。""";

    private final AgentSkillRegistry skillRegistry;
    private final AgentSkillProperties skillProperties;

    public String appendTo(String persona) {
        if (!skillProperties.isResident()) {
            return persona;
        }
        List<AgentSkill> skills = skillRegistry.listEnabled();
        if (skills.isEmpty()) {
            return persona;
        }
        String manuals = skills.stream()
                .map(skill -> "技能「%s」\n适用条件：%s\n\n%s".formatted(skill.name(),
                        StrUtil.emptyIfNull(skill.description()), StrUtil.emptyIfNull(skill.content()).strip()))
                .collect(Collectors.joining("\n\n---\n\n"));
        return persona + "\n\n" + HEADER + "\n\n" + manuals;
    }
}
