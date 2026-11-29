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

import com.nageoffer.ai.ragent.agent.model.AnthropicMessagesChatModel;
import com.nageoffer.ai.ragent.infra.trace.ModelGenerationSpans;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.Model;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 上下文摘要的模型调用节点：摘要器直接调模型、不经过中间件链，不补这一层 LangFuse 里就没有这次调用的用量
 * <p>
 * 只记模型与用量不记正文，摘要正文已存 t_agent_context_compaction
 */
public final class AgentSummaryTracer {

    private static final String SPAN_NAME = "context_compaction";

    private AgentSummaryTracer() {
    }

    /**
     * 上下文里没有根 span 即追踪未开启，原样执行
     */
    public static List<ChatResponse> trace(RuntimeContext ctx, Model model, Supplier<List<ChatResponse>> call) {
        Span root = AgentRunTracer.rootSpan(ctx);
        if (root == null) {
            return call.get();
        }
        return traceModelCall(root.storeInContext(Context.root()), SPAN_NAME, RagentAttributes.PURPOSE_CONTEXT_COMPACTION,
                model, span -> {
                    // 与工具体同理：挂在根下、和轮次是兄弟，归哪一轮只能靠这把键
                    AgentRunTracer.writeRoundIndex(span, ctx);
                    return call.get();
                });
    }

    /**
     * 不经中间件链的模型调用：节点生命周期交给 infra-ai，这里只补用量
     * OpenAI 兼容接入的非流式缓存写入量只在原始响应里，放个接收器让传输层截下；
     * 能带到模型所在的 boundedElastic 线程，靠的是官方中间件构造时注册的调度钩子
     */
    static List<ChatResponse> traceModelCall(Context parent, String spanName, String purpose, Model model,
                                             Function<Span, List<ChatResponse>> call) {
        AtomicReference<Integer> cacheWrite = new AtomicReference<>();
        return ModelGenerationSpans.traceUnder(parent.with(AgentTraceContextKeys.CACHE_WRITE_SINK, cacheWrite), spanName,
                purpose, GenAiAttributes.providerOf(model), model == null ? null : model.getModelName(), span -> {
                    List<ChatResponse> responses = call.apply(span);
                    writeUsage(span, responses, cacheWrite.get());
                    return responses;
                });
    }

    /**
     * 非流式正常只有一份用量；取最后非空的那份，不逐份累加
     * 缓存写入量 Anthropic 在响应元数据里，OpenAI 兼容由传输层截到 openAiCacheWrite
     */
    private static void writeUsage(Span span, List<ChatResponse> responses, Integer openAiCacheWrite) {
        ChatResponse last = null;
        for (ChatResponse response : responses) {
            if (response.getUsage() != null) {
                last = response;
            }
        }
        if (last != null) {
            ChatUsage usage = last.getUsage();
            Object cacheWrite = last.getMetadata() == null ? null
                    : last.getMetadata().get(AnthropicMessagesChatModel.METADATA_CACHE_WRITE_TOKENS);
            ModelGenerationSpans.writeUsage(span, usage.getInputTokens(), usage.getOutputTokens(), usage.getCachedTokens(),
                    cacheWrite instanceof Integer value ? value : openAiCacheWrite, usage.getTotalTokens());
        }
    }
}
