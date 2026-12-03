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

import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AgentSkillMaskingMiddlewareTest {

    private static final String MCP_TOOL = "return_submit";

    private final AgentSkillRegistry registry = mock(AgentSkillRegistry.class);
    private final AgentSkillProperties properties = new AgentSkillProperties();
    private final AgentSkillMaskingMiddleware middleware = new AgentSkillMaskingMiddleware(registry, properties);

    /**
     * 空集也要写进上下文：工具执行前的复查认这份结论，缺了会退回别的判定
     */
    @Test
    void shouldMaskNothingWhenResident() {
        properties.setResident(true);
        RuntimeContext context = context();
        ReasoningInput input = input();

        ReasoningInput passed = reason(context, input);

        assertThat(passed).isSameAs(input);
        assertThat(context.<Set<String>>get(AgentSkillMaskingMiddleware.MASKED_TOOLS_ATTRIBUTE)).isEmpty();
        verifyNoInteractions(registry);
    }

    private ReasoningInput reason(RuntimeContext context, ReasoningInput input) {
        AtomicReference<ReasoningInput> passed = new AtomicReference<>();
        middleware.onReasoning(null, context, input, next -> {
            passed.set(next);
            return Flux.empty();
        }).blockLast();
        return passed.get();
    }

    private static ReasoningInput input() {
        List<Msg> messages = List.of(Msg.builder().name("user").role(MsgRole.USER).textContent("帮我退货").build());
        List<ToolSchema> tools = List.of(tool(SkillLoadTool.TOOL_NAME), tool(MCP_TOOL), tool("search_knowledge"));
        return new ReasoningInput(messages, tools, null);
    }

    private static ToolSchema tool(String name) {
        return ToolSchema.builder().name(name).description(name).build();
    }

    private static RuntimeContext context() {
        return RuntimeContext.builder().userId("user-a").sessionId("session-a").build();
    }
}
