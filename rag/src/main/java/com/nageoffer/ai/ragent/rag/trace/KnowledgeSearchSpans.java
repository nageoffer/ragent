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

package com.nageoffer.ai.ragent.rag.trace;

import cn.hutool.core.util.StrUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.infra.trace.ModelGenerationSpans;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.RetrievalScope;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Agent 知识库检索的分阶段 span，挂在当前 OTel span 下
 * 条数总是记；子问题、意图、库名与段的定位信息跟着 Agent 侧的 capture-content 才记，资料原文只在工具输出里
 */
@Slf4j
public final class KnowledgeSearchSpans {

    private static final String INSTRUMENTATION_SCOPE = "com.nageoffer.ai.ragent.rag";

    private static final AttributeKey<String> OBSERVATION_INPUT = AttributeKey.stringKey("langfuse.observation.input");
    private static final AttributeKey<String> OBSERVATION_OUTPUT = AttributeKey.stringKey("langfuse.observation.output");

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * 追踪装配时由 Agent 侧推过来，默认不记内容：没装配追踪时阶段 span 本就不建
     */
    private static volatile boolean captureContent;

    public static final AttributeKey<Long> SUB_QUESTION_COUNT =
            AttributeKey.longKey("ragent.knowledge.sub_question_count");

    public static final AttributeKey<Long> INTENT_COUNT = AttributeKey.longKey("ragent.knowledge.intent_count");

    public static final AttributeKey<Long> INPUT_COUNT = AttributeKey.longKey("ragent.knowledge.input_count");

    public static final AttributeKey<Long> CHUNK_COUNT = AttributeKey.longKey("ragent.knowledge.chunk_count");

    private KnowledgeSearchSpans() {
    }

    public static void configure(boolean enabled) {
        captureContent = enabled;
    }

    /**
     * 阶段里有 chat 或 jev 请求的固定阶段，节点名与这些请求的用途成对定义；向量化与重排由 infra-ai 自己标
     */
    public enum Stage {

        QUERY_REWRITE("query_rewrite", ModelGenerationSpans.PURPOSE_QUERY_REWRITE),
        INTENT_RESOLVE("intent_resolve", ModelGenerationSpans.PURPOSE_INTENT_CLASSIFY),
        GUIDANCE("guidance", ModelGenerationSpans.PURPOSE_AMBIGUITY_CHECK);

        private final String spanName;
        private final String generationPurpose;

        Stage(String spanName, String generationPurpose) {
            this.spanName = spanName;
            this.generationPurpose = generationPurpose;
        }
    }

    public static <T> T trace(Stage stage, Supplier<T> body) {
        return trace(stage.spanName, stage.generationPurpose, body);
    }

    public static <T> T trace(String name, Supplier<T> body) {
        return trace(name, null, body);
    }

    /**
     * 当前没有有效 span 时只执行不记录：WorkFlow 问答也走这些方法，不能让它们各自变成一条孤立的根 trace
     */
    private static <T> T trace(String name, String generationPurpose, Supplier<T> body) {
        Context parent = Context.current();
        if (!Span.fromContext(parent).getSpanContext().isValid()) {
            return body.get();
        }
        Span span = GlobalOpenTelemetry.getTracer(INSTRUMENTATION_SCOPE)
                .spanBuilder(name)
                .setParent(parent)
                .startSpan();
        Context current = span.storeInContext(parent);
        if (generationPurpose != null) {
            current = ModelGenerationSpans.withPurpose(current, generationPurpose);
        }
        try (Scope ignored = current.makeCurrent()) {
            return body.get();
        } catch (RuntimeException | Error e) {
            span.setStatus(StatusCode.ERROR, e.getMessage());
            span.recordException(e);
            throw e;
        } finally {
            span.end();
        }
    }

    /**
     * 阶段吞掉异常走兜底时调用，否则 span 只会显示成功、0 条，分不清是服务故障还是库里没资料
     */
    public static void markFailed(Throwable e) {
        Span span = Span.current();
        span.setStatus(StatusCode.ERROR, e.getMessage());
        span.recordException(e);
    }

    /**
     * 写到当前 span 上，须在 {@link #trace} 的 body 里调用；没有 span 时是空操作
     */
    public static void count(AttributeKey<Long> key, long value) {
        Span.current().setAttribute(key, value);
    }

    /**
     * 本阶段的输入与输出，写到当前 span 上；不采内容或不在追踪链路里时 view 不求值
     */
    public static void input(Supplier<Object> view) {
        write(OBSERVATION_INPUT, view);
    }

    public static void output(Supplier<Object> view) {
        write(OBSERVATION_OUTPUT, view);
    }

    /**
     * 采集失败只丢这一条记录：异常传出去会被检索引擎当成处理器失败，跳过重排、改变交给模型的资料
     */
    private static void write(AttributeKey<String> key, Supplier<Object> view) {
        Span span = Span.current();
        if (!captureContent || !span.isRecording()) {
            return;
        }
        try {
            span.setAttribute(key, GSON.toJson(view.get()));
        } catch (RuntimeException e) {
            log.warn("检索阶段内容采集失败, 本条不记录, key={}", key.getKey(), e);
        }
    }

    /**
     * 改写阶段的输出：兜底指改写不可用、用原问题顶替，只看子题列表分不出来
     */
    public static void rewrite(RewriteResult result, boolean fallback) {
        output(() -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("rewritten", result.rewrittenQuestion());
            view.put("sub_questions", result.subQuestions());
            view.put("fallback", fallback);
            return view;
        });
    }

    /**
     * 选库结果写到当前的 retrieve 节点上：全局有三种来由，只看查了哪些库分不出来
     */
    public static void scope(String question, String reason, List<NodeScore> qualifiedIntents,
                             double threshold, RetrievalScope scope) {
        input(() -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("question", question);
            view.put("scope", scope.directed() ? "directed" : "global");
            view.put("reason", reason);
            view.put("top_score", scope.topScore());
            view.put("confidence_threshold", threshold);
            view.put("qualified_intents", intents(qualifiedIntents));
            view.put("target_collections", scope.targetCollections());
            view.put("supplement_collections", scope.supplementCollections());
            return view;
        });
    }

    public static List<Map<String, Object>> intents(List<NodeScore> scores) {
        return scores.stream().map(score -> {
            IntentNode node = score.getNode();
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("path", node == null ? null : StrUtil.blankToDefault(node.getFullPath(), node.getName()));
            view.put("score", score.getScore());
            return view;
        }).toList();
    }

    /**
     * NaN 与无穷不是合法 JSON 数值，按缺分记
     */
    private static Float finiteOrNull(Float score) {
        return score != null && Float.isFinite(score) ? score : null;
    }

    /**
     * 段只记定位信息：文档名与段号，富化没补上时退回段 id；排查时拿它与工具输出里的文档对照
     */
    public static List<Map<String, Object>> chunks(List<RetrievedChunk> chunks, Function<RetrievedChunk, Float> score) {
        return chunks.stream().map(chunk -> {
            Map<String, Object> view = new LinkedHashMap<>();
            if (StrUtil.isNotBlank(chunk.getDocName())) {
                view.put("doc", chunk.getDocName());
                view.put("chunk", chunk.getChunkIndex());
            } else {
                view.put("id", chunk.getId());
            }
            view.put("score", finiteOrNull(score.apply(chunk)));
            return view;
        }).toList();
    }
}
