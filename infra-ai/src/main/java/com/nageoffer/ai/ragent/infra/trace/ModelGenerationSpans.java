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

package com.nageoffer.ai.ragent.infra.trace;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nageoffer.ai.ragent.infra.enums.ModelCapability;
import com.nageoffer.ai.ragent.infra.http.ModelClientException;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 每次模型 HTTP 请求记一条 generation，挂在调用方当前的 span 下，只记模型与用量，不记正文
 * 用户、会话与任务由 Agent 侧的 SpanProcessor 从父节点抄下来，这里不写
 */
public final class ModelGenerationSpans {

    private static final String INSTRUMENTATION_SCOPE = "com.nageoffer.ai.ragent.infra";

    /**
     * 调用用途，下游按它归类成本；Agent 侧的取值在 RagentAttributes
     */
    public static final AttributeKey<String> PURPOSE = AttributeKey.stringKey("ragent.generation.purpose");

    public static final String PURPOSE_QUERY_REWRITE = "query_rewrite";
    public static final String PURPOSE_INTENT_CLASSIFY = "intent_classify";
    public static final String PURPOSE_AMBIGUITY_CHECK = "ambiguity_check";
    public static final String PURPOSE_EMBEDDING = "embedding";
    public static final String PURPOSE_RERANK = "rerank";

    /**
     * 调用方没声明用途，出现它说明有新的调用路径还没归类
     */
    public static final String PURPOSE_UNKNOWN = "unknown";


    private static final ContextKey<String> PURPOSE_IN_CONTEXT = ContextKey.named("ragent.generation.purpose");

    private static final AttributeKey<String> OBSERVATION_TYPE = AttributeKey.stringKey("langfuse.observation.type");
    private static final AttributeKey<String> USAGE_DETAILS = AttributeKey.stringKey("langfuse.observation.usage_details");
    private static final AttributeKey<String> PROVIDER_NAME = AttributeKey.stringKey("gen_ai.provider.name");
    private static final AttributeKey<String> REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    private ModelGenerationSpans() {
    }

    /**
     * 调用方声明这段上下文里 chat 与 jev 请求的用途；向量化与重排的用途固定，不读它
     */
    public static Context withPurpose(Context context, String purpose) {
        return context.with(PURPOSE_IN_CONTEXT, purpose);
    }

    /**
     * 当前没有有效 span 时原样执行：WorkFlow 问答与文档摄取也走这些客户端，不能各自变成孤立的根 trace
     * 节点名前缀与用途按能力定：chat 与 jev 取调用方在上下文里声明的用途，没声明记 unknown；向量化与重排用途固定
     *
     * @param provider 配置里的供应商 ID，标明这笔调用由谁计费
     */
    public static <T> T trace(ModelCapability capability, String provider, String model, Supplier<T> call) {
        Context parent = Context.current();
        if (!Span.fromContext(parent).getSpanContext().isValid()) {
            return call.get();
        }
        String operation = switch (capability) {
            case CHAT -> "chat";
            case EMBEDDING -> "embeddings";
            case RERANK -> "rerank";
            case JEV -> "jev";
        };
        String purpose = switch (capability) {
            case EMBEDDING -> PURPOSE_EMBEDDING;
            case RERANK -> PURPOSE_RERANK;
            case CHAT, JEV -> parent.get(PURPOSE_IN_CONTEXT);
        };
        return traceUnder(parent, model == null ? operation : operation + " " + model,
                purpose == null ? PURPOSE_UNKNOWN : purpose, provider, model, span -> call.get());
    }

    /**
     * 一次模型调用的节点生命周期：标成 generation、调用、抛出时标错并原样抛回、最后收口，Agent 侧不经中间件的调用也走这里
     * 父节点与节点名由调用方定；call 拿到的是本次节点，调用期间当前上下文是父节点加上它
     * 失败只标 ERROR 不写描述：上游异常的消息可能带着完整错误体，异常栈另有 recordException
     */
    public static <T> T traceUnder(Context parent, String spanName, String purpose, String provider, String model,
                                   Function<Span, T> call) {
        Span span = GlobalOpenTelemetry.getTracer(INSTRUMENTATION_SCOPE)
                .spanBuilder(spanName)
                .setParent(parent)
                .startSpan();
        span.setAttribute(OBSERVATION_TYPE, "generation");
        span.setAttribute(PURPOSE, purpose);
        if (provider != null) {
            span.setAttribute(PROVIDER_NAME, provider);
        }
        if (model != null) {
            span.setAttribute(REQUEST_MODEL, model);
        }
        try (Scope ignored = parent.with(span).makeCurrent()) {
            return call.apply(span);
        } catch (RuntimeException e) {
            span.setStatus(StatusCode.ERROR);
            span.setAttribute(ERROR_TYPE, e instanceof ModelClientException ex && ex.getErrorType() != null
                    ? ex.getErrorType().name().toLowerCase(Locale.ROOT) : e.getClass().getName());
            span.recordException(e);
            throw e;
        } finally {
            span.end();
        }
    }

    /**
     * 把响应里的 usage 写到当前 generation 上，不在 generation 里时不解析
     * 上游没报的项不写，不补 0；重排只报 total_tokens，它就是计费的输入量
     */
    public static void writeUsage(JsonObject response) {
        if (!Span.current().isRecording() || response == null
                || !(response.get("usage") instanceof JsonObject usage)) {
            return;
        }
        Integer input = intOf(usage, "prompt_tokens", "input_tokens");
        Integer output = intOf(usage, "completion_tokens", "output_tokens");
        Integer total = intOf(usage, "total_tokens");
        JsonObject prompt = usage.get("prompt_tokens_details") instanceof JsonObject value ? value : new JsonObject();
        writeUsage(Span.current(), input == null && output == null ? total : input, output,
                intOf(prompt, "cached_tokens"), intOf(prompt, "cache_write_tokens"), total);
    }

    /**
     * Agent 侧与 infra-ai 共用的 usage_details 写法，键名跟着 LangFuse 归一化 OpenAI 用量时的产出才对得上定价
     * input 是含缓存命中与写入的输入总量，拆开后 input、input_cached_tokens、cache_creation_input_tokens、output
     * 四项互不重叠，total 是上游的总计；传 null 的项不写这把键，缓存写入缺键表示未知
     * 不受 capture-content 管：token 数是计量口径，关内容时成本照样要算
     */
    public static void writeUsage(Span span, Integer input, Integer output, Integer cached, Integer cacheWrite,
                                  Integer total) {
        JsonObject details = new JsonObject();
        if (input != null) {
            int safeCached = cached == null ? 0 : Math.max(0, Math.min(cached, input));
            int safeWrite = cacheWrite == null ? 0 : Math.max(0, Math.min(cacheWrite, input - safeCached));
            details.addProperty("input", input - safeCached - safeWrite);
            if (cached != null) {
                details.addProperty("input_cached_tokens", safeCached);
            }
            if (cacheWrite != null) {
                details.addProperty("cache_creation_input_tokens", safeWrite);
            }
        }
        if (output != null) {
            details.addProperty("output", output);
        }
        if (total != null) {
            details.addProperty("total", total);
        }
        if (!details.isEmpty()) {
            span.setAttribute(USAGE_DETAILS, details.toString());
        }
    }

    private static Integer intOf(JsonObject json, String... keys) {
        for (String key : keys) {
            JsonElement value = json.get(key);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                return value.getAsInt();
            }
        }
        return null;
    }
}
