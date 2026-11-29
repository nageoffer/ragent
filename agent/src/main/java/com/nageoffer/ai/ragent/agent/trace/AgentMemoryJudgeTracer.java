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

import cn.hutool.core.util.StrUtil;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.opentelemetry.context.Context;

import java.util.List;
import java.util.function.Supplier;

/**
 * 长期记忆 Judge 的模型调用节点：Judge 直接调模型、不经过中间件链，不补这一层就没有这次调用的用量
 * 主动整理挂在 flush_memory 工具体下；后台学习在轮次结束后异步跑，自成一条 trace；只记模型与用量不记正文
 */
public final class AgentMemoryJudgeTracer {

    private static final String SPAN_NAME = "memory_judge";

    /**
     * 追踪装配时打开：后台学习没有父节点可看，只能凭它判断追踪开没开
     */
    private static volatile boolean enabled;

    private AgentMemoryJudgeTracer() {
    }

    static void configure(boolean on) {
        enabled = on;
    }

    /**
     * 后台学习的身份取自被判断的发言：线程上没有 RuntimeContext，会话记为这批发言里最后一条所在的会话
     */
    public static ChatResponse trace(String purpose, String userId, String conversationId, Model model,
                                     Supplier<ChatResponse> call) {
        if (!enabled) {
            return call.get();
        }
        boolean background = RagentAttributes.PURPOSE_MEMORY_JUDGE_BACKGROUND.equals(purpose);
        // 释放钩子所在线程上可能还挂着上一轮的根，挂上去就成了它结束之后才开始的子节点，后台学习一律另起
        Context parent = background ? Context.root() : Context.current();
        return AgentSummaryTracer.traceModelCall(parent, SPAN_NAME, purpose, model, span -> {
            // 后台学习自成一条 trace 的根，身份只能自己写；主动整理挂在工具体下，身份从父节点抄
            if (background) {
                span.setAttribute(RagentAttributes.CONTRACT_VERSION, RagentAttributes.CONTRACT_VERSION_VALUE);
                if (StrUtil.isNotBlank(userId)) {
                    span.setAttribute(AgentTraceAttributes.USER_ID, userId);
                }
                if (StrUtil.isNotBlank(conversationId)) {
                    span.setAttribute(AgentTraceAttributes.SESSION_ID, conversationId);
                }
            }
            return List.of(call.get());
        }).get(0);
    }
}
