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

package com.nageoffer.ai.ragent.agent.confirm;

import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 用户取消工具执行后的口径修正；确认卡预览没取到的规则拒绝也在这里改写成模型能照着做的说明
 */
@Component
@ConditionalOnAgentEngine
public class AgentConfirmDenialMiddleware implements MiddlewareBase {

    /**
     * 框架 ReActAgent.applyConfirmResults 的默认拒绝文案
     */
    private static final String FRAMEWORK_DENIAL = "Permission denied by user";

    /**
     * 框架对规则拒绝的固定文案，PermissionDecision.deny 的理由不会传给模型
     */
    private static final String FRAMEWORK_RULE_DENIAL = "Permission denied by rules";

    /**
     * 只改写用户取消的拒绝文案，规则拒绝不动
     */
    private static final String DENIAL_EXPLANATION = """
            用户在确认卡片上点了取消，这次操作没有执行。这不是权限不足，也不是系统故障。
            请如实告诉用户操作已取消；等用户确认后再重新发起。""";

    /**
     * 确认卡预览没取到时的拒绝：本次没有弹卡、没有执行；重新发起仍要先预览，补查订单解决不了预览故障
     */
    private static final String PREVIEW_FAILED_EXPLANATION = """
            确认卡预览暂时不可用，本次未弹出确认卡，也未执行操作。这不是用户取消或权限不足。
            请如实说明暂时无法完成，稍后重试，不要在本轮反复查单、重新发起来补救预览故障。""";

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext runtimeContext, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        return next.apply(rewrite(rewritePreviewFailures(input, AgentConfirmPreviews.from(runtimeContext))));
    }

    /**
     * 规则拒绝里只改写确认卡预览没取到的那几次，其他规则拒绝原样保留
     */
    static ReasoningInput rewritePreviewFailures(ReasoningInput input, AgentConfirmPreviews previews) {
        if (previews == null) {
            return input;
        }
        Map<String, ToolUseBlock> calls = new HashMap<>();
        input.messages().forEach(msg -> msg.getContent().forEach(block -> {
            if (block instanceof ToolUseBlock call && call.getId() != null) {
                calls.put(call.getId(), call);
            }
        }));
        boolean changed = false;
        List<Msg> rebuilt = new ArrayList<>();
        for (Msg msg : input.messages()) {
            if (msg.getRole() != MsgRole.TOOL) {
                rebuilt.add(msg);
                continue;
            }
            List<ContentBlock> blocks = msg.getContent().stream()
                    .map(block -> block instanceof ToolResultBlock result && isPreviewFailure(result, calls, previews)
                            ? new ToolResultBlock(result.getId(), result.getName(),
                            List.of(TextBlock.builder().text(PREVIEW_FAILED_EXPLANATION).build()),
                            result.getMetadata(), result.getState())
                            : block)
                    .toList();
            if (blocks.equals(msg.getContent())) {
                rebuilt.add(msg);
                continue;
            }
            changed = true;
            rebuilt.add(Msg.builder().id(msg.getId()).name(msg.getName()).role(msg.getRole())
                    .content(blocks).metadata(msg.getMetadata()).build());
        }
        return changed ? new ReasoningInput(rebuilt, input.tools(), input.options()) : input;
    }

    private static boolean isPreviewFailure(ToolResultBlock block, Map<String, ToolUseBlock> calls,
                                            AgentConfirmPreviews previews) {
        ToolUseBlock call = calls.get(block.getId());
        return block.getState() == ToolResultState.DENIED && FRAMEWORK_RULE_DENIAL.equals(plainText(block))
                && call != null && previews.failed(call.getName(), call.getInput());
    }

    /**
     * 有被拒工具时才重建消息列表
     */
    static ReasoningInput rewrite(ReasoningInput input) {
        List<Msg> messages = input.messages();
        if (messages.stream().noneMatch(AgentConfirmDenialMiddleware::isUserDenial)) {
            return input;
        }
        List<Msg> rebuilt = messages.stream()
                .map(msg -> isUserDenial(msg) ? explain(msg) : msg)
                .toList();
        return new ReasoningInput(rebuilt, input.tools(), input.options());
    }

    private static boolean isUserDenial(Msg msg) {
        return msg.getRole() == MsgRole.TOOL && msg.getContent().stream()
                .anyMatch(block -> block instanceof ToolResultBlock result && isUserDenial(result));
    }

    private static boolean isUserDenial(ToolResultBlock block) {
        return block.getState() == ToolResultState.DENIED && FRAMEWORK_DENIAL.equals(plainText(block));
    }

    /**
     * 只替换拒绝块的正文，id 和 name 不动以保持与调用的配对关系
     */
    private static Msg explain(Msg msg) {
        List<ContentBlock> rebuilt = msg.getContent().stream()
                .map(block -> block instanceof ToolResultBlock result && isUserDenial(result)
                        ? new ToolResultBlock(result.getId(), result.getName(),
                        List.of(TextBlock.builder().text(DENIAL_EXPLANATION).build()),
                        result.getMetadata(), result.getState())
                        : block)
                .toList();
        return Msg.builder()
                .id(msg.getId())
                .name(msg.getName())
                .role(msg.getRole())
                .content(rebuilt)
                .metadata(msg.getMetadata())
                .build();
    }

    private static String plainText(ToolResultBlock block) {
        return block.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .collect(Collectors.joining())
                .trim();
    }
}
