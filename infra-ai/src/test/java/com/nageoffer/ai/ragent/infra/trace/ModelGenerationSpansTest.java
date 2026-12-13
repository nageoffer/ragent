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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.infra.chat.BaiLianChatClient;
import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import com.nageoffer.ai.ragent.infra.embedding.BaiLianEmbeddingClient;
import com.nageoffer.ai.ragent.infra.enums.ModelCapability;
import com.nageoffer.ai.ragent.infra.jev.JevClient;
import com.nageoffer.ai.ragent.infra.jev.JevNoulQuestion;
import com.nageoffer.ai.ragent.infra.jev.JevRequest;
import com.nageoffer.ai.ragent.infra.jev.JevTarget;
import com.nageoffer.ai.ragent.infra.model.ModelHealthStore;
import com.nageoffer.ai.ragent.infra.model.ModelRoutingExecutor;
import com.nageoffer.ai.ragent.infra.model.ModelTarget;
import com.nageoffer.ai.ragent.infra.rerank.BaiLianRerankClient;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 每次模型 HTTP 请求一条 generation：用途、模型、供应商与用量，响应体用 src/test/resources 里的真实样本
 * 用 JDK 自带 HttpServer 起真实端点：mockwebserver 4.x 与本项目的 okhttp 5.x 不同源
 */
class ModelGenerationSpansTest {

    private static final AttributeKey<String> OBSERVATION_TYPE = AttributeKey.stringKey("langfuse.observation.type");
    private static final AttributeKey<String> USAGE_DETAILS = AttributeKey.stringKey("langfuse.observation.usage_details");
    private static final AttributeKey<String> REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");
    private static final AttributeKey<String> PROVIDER_NAME = AttributeKey.stringKey("gen_ai.provider.name");
    private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    private final List<SpanData> exported = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger requestCount = new AtomicInteger();

    private SdkTracerProvider tracerProvider;
    private HttpServer server;

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new CollectingExporter(exported)))
                .build();
        GlobalOpenTelemetry.set(OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        tracerProvider.close();
        GlobalOpenTelemetry.resetForTest();
    }

    /**
     * 百炼兼容接口把缓存命中放在 prompt_tokens_details 里且含在 prompt_tokens 内，拆出来单列才不会算两遍
     */
    @Test
    void shouldRecordChatGenerationWithPurposeFromContextAndUsage() throws IOException {
        serve(sample("bailian/qwen-flash-chat.json"));
        BaiLianChatClient client = new BaiLianChatClient();
        ReflectionTestUtils.setField(client, "syncHttpClient", new OkHttpClient());

        Span stage = stage("query_rewrite");
        inStage(stage, ModelGenerationSpans.PURPOSE_QUERY_REWRITE, () -> client.chat(
                ChatRequest.builder().messages(List.of(ChatMessage.user("问题"))).build(), target("qwen-flash", "chat")));

        SpanData generation = only("chat qwen-flash");
        assertThat(generation.getParentSpanId()).isEqualTo(stage.getSpanContext().getSpanId());
        assertThat(generation.getAttributes().get(OBSERVATION_TYPE)).isEqualTo("generation");
        assertThat(generation.getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("query_rewrite");
        assertThat(generation.getAttributes().get(REQUEST_MODEL)).isEqualTo("qwen-flash");
        assertThat(generation.getAttributes().get(PROVIDER_NAME)).isEqualTo("bailian");
        assertThat(generation.getAttributes().get(USAGE_DETAILS))
                .isEqualTo("{\"input\":2955,\"input_cached_tokens\":0,\"output\":21,\"total\":2976}");
    }

    /**
     * 标准档降级会走到 DeepSeek：缓存命中含在 prompt_tokens 里，不拆出来就按全价多算一遍
     */
    @Test
    void shouldSplitCacheHitOutOfInputTokens() throws IOException {
        JsonObject chunk = JsonParser.parseString(sample("deepseek/deepseek-flash-cache-hit-usage-chunk.json")).getAsJsonObject();

        inStage(stage("intent_resolve"), null, () -> ModelGenerationSpans.trace(ModelCapability.CHAT,
                "deepseek", "deepseek-flash", () -> {
                    ModelGenerationSpans.writeUsage(chunk);
                    return null;
                }));

        assertThat(only("chat deepseek-flash").getAttributes().get(USAGE_DETAILS))
                .isEqualTo("{\"input\":143,\"input_cached_tokens\":2688,\"output\":64,\"total\":2895}");
    }

    /**
     * Kimi 的缓存写入同样含在 prompt_tokens 里，样本这次没报命中，就不写命中那把键
     */
    @Test
    void shouldSplitCacheWriteOutOfInputTokens() throws IOException {
        JsonObject response = JsonParser.parseString(sample("kimi/kimi-k3.1-pro-cache-write.json")).getAsJsonObject();

        inStage(stage("query_rewrite"), null, () -> ModelGenerationSpans.trace(ModelCapability.CHAT,
                "kimi", "kimi-k3.1-pro", () -> {
                    ModelGenerationSpans.writeUsage(response);
                    return null;
                }));

        assertThat(only("chat kimi-k3.1-pro").getAttributes().get(USAGE_DETAILS))
                .isEqualTo("{\"input\":140,\"cache_creation_input_tokens\":2816,\"output\":32,\"total\":2988}");
    }

    /**
     * 向量化与重排只报 total_tokens，它就是按 Token 计费的输入量；用途由服务类型定，不看上下文
     */
    @Test
    void shouldRecordEmbeddingAndRerankUsageAsInputTokens() throws IOException {
        serve(sample("bailian/text-embedding-v4.json"));
        BaiLianEmbeddingClient embedding = new BaiLianEmbeddingClient(new OkHttpClient());
        Span stage = stage("channel vector");
        inStage(stage, ModelGenerationSpans.PURPOSE_QUERY_REWRITE,
                () -> embedding.embed("AirPods Pro 左耳没声音", target("text-embedding-v4", "embedding")));

        SpanData embed = only("embeddings text-embedding-v4");
        assertThat(embed.getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("embedding");
        assertThat(embed.getAttributes().get(USAGE_DETAILS)).isEqualTo("{\"input\":10,\"total\":10}");

        server.stop(0);
        serve(sample("bailian/qwen3-rerank.json"));
        BaiLianRerankClient rerank = new BaiLianRerankClient(new OkHttpClient());
        inStage(stage("rerank"), null, () -> rerank.rerank("AirPods Pro 左耳没声音", List.of(
                RetrievedChunk.builder().id("c1").text("左耳无声可先重置耳机").build(),
                RetrievedChunk.builder().id("c2").text("iPhone 电池保养建议").build()), 2, target("qwen3-rerank", "rerank")));

        SpanData reranked = only("rerank qwen3-rerank");
        assertThat(reranked.getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("rerank");
        assertThat(reranked.getAttributes().get(USAGE_DETAILS)).isEqualTo("{\"input\":64,\"total\":64}");
    }

    /**
     * Jev 的用量键是 input_tokens / output_tokens，没报 total 就不写 total
     */
    @Test
    void shouldMapJevUsage() throws IOException {
        serve("{\"answers\":{\"n0\":{\"type\":\"noul\",\"noul\":0.91}},"
                + "\"usage\":{\"input_tokens\":312,\"output_tokens\":48}}");
        JevClient client = new JevClient(new AIModelProperties(), new OkHttpClient());
        JevTarget target = new JevTarget(baseUrl() + "/jev", "key", "typesafe/jev-1.14", "zenmux");

        inStage(stage("intent_resolve"), ModelGenerationSpans.PURPOSE_INTENT_CLASSIFY, () -> client.evaluate(
                new JevRequest("问题", List.of(new JevNoulQuestion("n0", "命题", null, null))), target));

        SpanData generation = only("jev typesafe/jev-1.14");
        assertThat(generation.getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("intent_classify");
        assertThat(generation.getAttributes().get(PROVIDER_NAME)).isEqualTo("zenmux");
        assertThat(generation.getAttributes().get(USAGE_DETAILS)).isEqualTo("{\"input\":312,\"output\":48}");
    }

    /**
     * 首选失败、次选成功：两次真实请求各一条，失败的标 ERROR 且没有用量，阶段 span 下挂两条
     */
    @Test
    void shouldRecordEveryAttemptWhenFallingBack() throws IOException {
        serveFailingPrimary();
        BaiLianChatClient client = new BaiLianChatClient();
        ReflectionTestUtils.setField(client, "syncHttpClient", new OkHttpClient());
        ModelHealthStore healthStore = mock(ModelHealthStore.class);
        ModelTarget primary = target("qwen-flash", "primary");
        ModelTarget fallback = target("qwen-plus", "chat");
        when(healthStore.allowCall(primary.id())).thenReturn(new ModelHealthStore.CallPermit(primary.id(), 0L));
        when(healthStore.allowCall(fallback.id())).thenReturn(new ModelHealthStore.CallPermit(fallback.id(), 0L));
        ModelRoutingExecutor executor = new ModelRoutingExecutor(healthStore);

        Span stage = stage("guidance");
        inStage(stage, ModelGenerationSpans.PURPOSE_AMBIGUITY_CHECK, () -> executor.executeWithFallback(
                ModelCapability.CHAT, List.of(primary, fallback), target -> client,
                (each, target) -> each.chat(ChatRequest.builder().messages(List.of(ChatMessage.user("问题"))).build(), target)));

        assertThat(requestCount).hasValue(2);
        List<SpanData> attempts = exported.stream()
                .filter(span -> stage.getSpanContext().getSpanId().equals(span.getParentSpanId()))
                .toList();
        assertThat(attempts).extracting(SpanData::getName).containsExactly("chat qwen-flash", "chat qwen-plus");
        assertThat(attempts.get(0).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(attempts.get(0).getAttributes().get(USAGE_DETAILS)).isNull();
        assertThat(attempts.get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(attempts.get(1).getAttributes().get(USAGE_DETAILS)).isNotNull();
        assertThat(attempts).allSatisfy(span -> assertThat(span.getAttributes().get(ModelGenerationSpans.PURPOSE))
                .isEqualTo("ambiguity_check"));
    }

    /**
     * WorkFlow 问答与文档摄取没有父 span，客户端照常调用，不开孤立的根 trace
     */
    @Test
    void shouldRecordNothingWithoutParentSpan() throws IOException {
        serve(sample("bailian/qwen-flash-chat.json"));
        BaiLianChatClient client = new BaiLianChatClient();
        ReflectionTestUtils.setField(client, "syncHttpClient", new OkHttpClient());

        String content = client.chat(ChatRequest.builder().messages(List.of(ChatMessage.user("问题"))).build(),
                target("qwen-flash", "chat"));

        assertThat(content).startsWith("可以");
        assertThat(requestCount).hasValue(1);
        assertThat(exported).isEmpty();
    }

    /**
     * 入口审核在根节点之前：声明了 sink 就照常调用、当场不导出，降级的两次各记一条，补写时挂到给定父节点下
     */
    @Test
    void shouldDeferEveryAttemptWithoutParentAndReplayUnderLaterParent() throws IOException {
        serveFailingPrimary();
        BaiLianChatClient client = new BaiLianChatClient();
        ReflectionTestUtils.setField(client, "syncHttpClient", new OkHttpClient());
        ModelHealthStore healthStore = mock(ModelHealthStore.class);
        ModelTarget primary = target("qwen-flash", "primary");
        ModelTarget fallback = target("qwen-plus", "chat");
        when(healthStore.allowCall(primary.id())).thenReturn(new ModelHealthStore.CallPermit(primary.id(), 0L));
        when(healthStore.allowCall(fallback.id())).thenReturn(new ModelHealthStore.CallPermit(fallback.id(), 0L));
        ModelRoutingExecutor executor = new ModelRoutingExecutor(healthStore);
        List<ModelGenerationSpans.DeferredGeneration> sink = new ArrayList<>();

        Context review = ModelGenerationSpans.withDeferred(
                ModelGenerationSpans.withPurpose(Context.root(), "input_guard"), sink);
        try (Scope ignored = review.makeCurrent()) {
            executor.executeWithFallback(ModelCapability.CHAT, List.of(primary, fallback), target -> client,
                    (each, target) -> each.chat(ChatRequest.builder().messages(List.of(ChatMessage.user("问题"))).build(), target));
        }

        assertThat(requestCount).hasValue(2);
        assertThat(exported).as("没有父节点，当场不导出").isEmpty();
        assertThat(sink).extracting(ModelGenerationSpans.DeferredGeneration::spanName)
                .containsExactly("chat qwen-flash", "chat qwen-plus");
        assertThat(sink.get(0).errorType()).isNotNull();
        assertThat(sink.get(0).usageDetails()).isNull();
        assertThat(sink.get(1).errorType()).isNull();

        Span guard = stage("input_guard");
        sink.forEach(generation -> ModelGenerationSpans.replay(Context.root().with(guard), generation));
        guard.end();

        List<SpanData> attempts = exported.stream()
                .filter(span -> guard.getSpanContext().getSpanId().equals(span.getParentSpanId()))
                .toList();
        assertThat(attempts).extracting(SpanData::getName).containsExactly("chat qwen-flash", "chat qwen-plus");
        assertThat(attempts).allSatisfy(span -> {
            assertThat(span.getAttributes().get(OBSERVATION_TYPE)).isEqualTo("generation");
            assertThat(span.getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("input_guard");
            assertThat(span.getAttributes().get(PROVIDER_NAME)).isEqualTo("bailian");
        });
        assertThat(attempts.get(0).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(attempts.get(0).getAttributes().get(ERROR_TYPE)).isEqualTo(sink.get(0).errorType());
        assertThat(attempts.get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(attempts.get(1).getAttributes().get(USAGE_DETAILS))
                .isEqualTo("{\"input\":2955,\"input_cached_tokens\":0,\"output\":21,\"total\":2976}");
        assertThat(attempts.get(1).getStartEpochNanos()).isEqualTo(epochNanos(sink.get(1).startedAt()));
        assertThat(attempts.get(1).getEndEpochNanos()).isEqualTo(epochNanos(sink.get(1).endedAt()));
    }

    /**
     * 调用方没声明用途时写 unknown，新的调用路径能被看出来
     */
    @Test
    void shouldMarkUnknownPurposeWhenCallerDidNotDeclare() throws IOException {
        serve(sample("bailian/qwen-flash-chat.json"));
        BaiLianChatClient client = new BaiLianChatClient();
        ReflectionTestUtils.setField(client, "syncHttpClient", new OkHttpClient());

        inStage(stage("some_stage"), null, () -> client.chat(
                ChatRequest.builder().messages(List.of(ChatMessage.user("问题"))).build(), target("qwen-flash", "chat")));

        assertThat(only("chat qwen-flash").getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("unknown");
    }

    private Span stage(String name) {
        return tracerProvider.get("test").spanBuilder(name).startSpan();
    }

    private static <T> void inStage(Span stage, String purpose, Supplier<T> body) {
        Context context = stage.storeInContext(Context.current());
        if (purpose != null) {
            context = ModelGenerationSpans.withPurpose(context, purpose);
        }
        try (Scope ignored = context.makeCurrent()) {
            body.get();
        } finally {
            stage.end();
        }
    }

    private SpanData only(String name) {
        List<SpanData> matched = exported.stream().filter(span -> span.getName().equals(name)).toList();
        assertThat(matched).as("名为 %s 的 span，实际导出 %s", name, exported.stream().map(SpanData::getName).toList())
                .hasSize(1);
        return matched.get(0);
    }

    private static long epochNanos(Instant instant) {
        return TimeUnit.SECONDS.toNanos(instant.getEpochSecond()) + instant.getNano();
    }

    /**
     * /primary 回 500，其余路径回百炼的正常样本
     */
    private void serveFailingPrimary() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] ok = sample("bailian/qwen-flash-chat.json").getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            boolean primary = exchange.getRequestURI().getPath().equals("/primary");
            byte[] body = primary ? "{\"error\":{\"code\":\"InternalError\"}}".getBytes(StandardCharsets.UTF_8) : ok;
            exchange.sendResponseHeaders(primary ? 500 : 200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    private void serve(String responseJson) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = responseJson.getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private ModelTarget target(String model, String path) {
        AIModelProperties.ProviderConfig provider = new AIModelProperties.ProviderConfig();
        provider.setUrl(baseUrl());
        provider.setApiKey("test-key");
        provider.setEndpoints(Map.of("chat", "/" + path, "embedding", "/" + path, "rerank", "/" + path));
        AIModelProperties.ModelCandidate candidate = new AIModelProperties.ModelCandidate();
        candidate.setId(model);
        candidate.setProvider("bailian");
        candidate.setModel(model);
        candidate.setDimension(1024);
        return new ModelTarget(model, candidate, provider, null);
    }

    private static String sample(String path) throws IOException {
        try (InputStream in = ModelGenerationSpansTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("测试资源 %s", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private record CollectingExporter(List<SpanData> sink) implements SpanExporter {

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            sink.addAll(spans);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
