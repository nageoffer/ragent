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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.enums.ModelCapability;
import com.nageoffer.ai.ragent.infra.enums.Tier;
import com.nageoffer.ai.ragent.infra.rerank.RerankService;
import com.nageoffer.ai.ragent.infra.trace.ModelGenerationSpans;
import com.nageoffer.ai.ragent.rag.config.OrchestrationProperties;
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.config.ThreadPoolExecutorConfig;
import com.nageoffer.ai.ragent.rag.core.intent.DefaultIntentClassifier;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.intent.IntentTreeCacheManager;
import com.nageoffer.ai.ragent.rag.core.prompt.ContextFormatter;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.retrieval.MultiChannelRetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.KbCollectionProvider;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.RetrievalScopeResolver;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelType;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor.RerankPostProcessor;
import com.nageoffer.ai.ragent.rag.core.rewrite.MultiQuestionRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryTermMappingService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dao.mapper.IntentNodeMapper;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.enums.IntentKind;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 只看追踪数据排查漏答：每道子题的分类调用、分类结果、走全局的原因、重排名单都要能顺着一条 trace 读出来
 * 分类器、意图解析、选库与检索引擎用真实实现，只替换模型、知识库列表与向量通道
 */
class KnowledgeSearchTraceContentTest {

    private static final AttributeKey<String> INPUT = AttributeKey.stringKey("langfuse.observation.input");
    private static final AttributeKey<String> OUTPUT = AttributeKey.stringKey("langfuse.observation.output");
    private static final String BROKEN = "AirPods Pro 左耳没声音能换货吗？";
    private static final String WEAK = "换货要多少天内申请？";

    private final List<SpanData> exported = Collections.synchronizedList(new ArrayList<>());
    private final ThreadPoolExecutorConfig pools = new ThreadPoolExecutorConfig();
    private SdkTracerProvider tracerProvider;
    private double weakScore = 0.38;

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
        KnowledgeSearchSpans.configure(false);
        tracerProvider.close();
        GlobalOpenTelemetry.resetForTest();
    }

    /**
     * 两道题都走全局，第一道是分类失败降级为空，第二道是分类正常、唯一候选 0.38 没过选库的 0.4
     */
    @Test
    void shouldTellClassifyFailureFromNoQualifiedIntent() {
        KnowledgeSearchSpans.configure(true);

        runKnowledgeSearch();

        SpanData broken = spanWithInput("classify #", BROKEN);
        SpanData weak = spanWithInput("classify #", WEAK);
        assertThat(broken.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(weak.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(weak.getAttributes().get(OUTPUT)).isEqualTo("[{\"path\":\"售后服务 > 退换货政策\",\"score\":0.38}]");
        for (SpanData classify : List.of(broken, weak)) {
            List<SpanData> calls = childrenOf(classify);
            assertThat(calls).as("每道题的模型调用挂在它自己的节点下").hasSize(1);
            assertThat(calls.get(0).getAttributes().get(ModelGenerationSpans.PURPOSE)).isEqualTo("intent_classify");
        }
        for (String question : List.of(BROKEN, WEAK)) {
            assertThat(spanWithInput("retrieve #", question).getAttributes().get(INPUT))
                    .contains("\"scope\":\"global\"", "\"reason\":\"no_qualified_intent\"", "\"qualified_intents\":[]");
        }
        SpanData rerank = exported.stream().filter(span -> span.getName().equals("rerank")).findFirst().orElseThrow();
        assertThat(rerank.getAttributes().get(INPUT)).contains("\"doc\":\"7天无理由退换政策.md\"", "\"chunk\":3");
        assertThat(rerank.getAttributes().get(OUTPUT)).contains("\"doc\":\"7天无理由退换政策.md\"");
    }

    /**
     * 有合格意图（≥0.4）但最高分没到定向阈值 0.6，走全局的原因才是分数不够
     */
    @Test
    void shouldNameBelowThresholdWhenQualifiedIntentIsNotConfident() {
        KnowledgeSearchSpans.configure(true);
        weakScore = 0.55;

        runKnowledgeSearch();

        assertThat(spanWithInput("retrieve #", WEAK).getAttributes().get(INPUT))
                .contains("\"reason\":\"below_threshold\"", "\"top_score\":0.55", "\"confidence_threshold\":0.6");
    }

    /**
     * 改写结果不可用时用原问题兜底，只看子题列表分不出是改写成这样还是兜底，得靠 fallback 标出来
     */
    @Test
    void shouldMarkRewriteFallback() {
        KnowledgeSearchSpans.configure(true);

        String parsed = rewriteOutput("{\"rewrite\":\"AirPods Pro 左耳无声的换货期限\",\"sub_questions\":[\"换货期限\"]}");
        String fallback = rewriteOutput("这不是 JSON");

        assertThat(parsed).contains("\"sub_questions\":[\"换货期限\"]", "\"fallback\":false");
        assertThat(fallback).contains("\"sub_questions\":[\"" + BROKEN + "\"]", "\"fallback\":true");
    }

    private String rewriteOutput(String reply) {
        LLMService llmService = mock(LLMService.class);
        when(llmService.chat(any(ChatRequest.class), any(Tier.class))).thenReturn(reply);
        QueryTermMappingService terms = mock(QueryTermMappingService.class);
        when(terms.normalize(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        RAGConfigProperties config = new RAGConfigProperties();
        config.setQueryRewriteEnabled(true);
        MultiQuestionRewriteService rewrite = new MultiQuestionRewriteService(llmService, config, terms,
                mock(PromptTemplateLoader.class));
        exported.clear();
        Span tool = tracerProvider.get("test").spanBuilder("execute_tool search_knowledge").startSpan();
        try (Scope ignored = tool.makeCurrent()) {
            KnowledgeSearchSpans.trace(KnowledgeSearchSpans.Stage.QUERY_REWRITE, () -> rewrite.rewriteWithSplit(BROKEN, List.of()));
        } finally {
            tool.end();
        }
        return exported.stream().filter(span -> span.getName().equals("query_rewrite")).findFirst().orElseThrow()
                .getAttributes().get(OUTPUT);
    }

    /**
     * 当前单向量通道与默认预算下，召回的段全部送进重排，两边条数相等才能拿重排名单核对目标段
     */
    @Test
    void shouldSendEveryRecalledChunkToRerankUnderSingleVectorChannel() {
        runKnowledgeSearch();

        for (String retrieve : List.of("retrieve #1", "retrieve #2")) {
            SpanData parent = exported.stream().filter(span -> span.getName().equals(retrieve)).findFirst().orElseThrow();
            SpanData channel = childrenOf(parent).stream().filter(span -> span.getName().equals("channel vector"))
                    .findFirst().orElseThrow();
            SpanData rerank = childrenOf(parent).stream().filter(span -> span.getName().equals("rerank"))
                    .findFirst().orElseThrow();
            assertThat(rerank.getAttributes().get(KnowledgeSearchSpans.INPUT_COUNT))
                    .isEqualTo(channel.getAttributes().get(KnowledgeSearchSpans.CHUNK_COUNT));
        }
    }

    /**
     * 召回分是 NaN 的段照样要进重排：采集开关只能多一份记录，不能让重排被跳过、换掉交给模型的资料
     * 开启时的记录要是合法 JSON，NaN 按缺分记；严格解析用 Jackson，Gson 的解析器会放过裸 NaN
     */
    @Test
    void shouldKeepRerankAndChunksUnchangedWhenCapturingNonFiniteScores() throws Exception {
        List<String> off = retrieveWithNaNScore(false);
        List<String> on = retrieveWithNaNScore(true);

        assertThat(on).isEqualTo(off).containsExactly("c-7day");
        SpanData rerank = exported.stream().filter(span -> span.getName().equals("rerank")).findFirst().orElseThrow();
        JsonNode input = new ObjectMapper().readTree(rerank.getAttributes().get(INPUT));
        assertThat(input).hasSize(2);
        assertThat(input.get(0).has("score")).as("NaN 按缺分记").isFalse();
        assertThat(input.get(1).get("score").floatValue()).isEqualTo(0.64F);
    }

    /**
     * 采集本身抛出时只丢这一条记录，阶段照常返回、也不标失败
     */
    @Test
    void shouldDropOnlyTheRecordWhenCaptureFails() {
        KnowledgeSearchSpans.configure(true);
        Span tool = tracerProvider.get("test").spanBuilder("execute_tool search_knowledge").startSpan();
        String result;
        try (Scope ignored = tool.makeCurrent()) {
            result = KnowledgeSearchSpans.trace("rerank", () -> {
                KnowledgeSearchSpans.output(() -> {
                    throw new IllegalStateException("采集出错");
                });
                return "重排结果";
            });
        } finally {
            tool.end();
        }

        assertThat(result).isEqualTo("重排结果");
        SpanData rerank = exported.stream().filter(span -> span.getName().equals("rerank")).findFirst().orElseThrow();
        assertThat(rerank.getAttributes().get(OUTPUT)).isNull();
        assertThat(rerank.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    }

    /**
     * 返回最终交给模型的段 id；每次只调一次重排、只留第一段
     */
    private List<String> retrieveWithNaNScore(boolean capture) {
        KnowledgeSearchSpans.configure(capture);
        exported.clear();
        SearchChannel channel = mock(SearchChannel.class);
        when(channel.getName()).thenReturn("VectorSearch");
        when(channel.getType()).thenReturn(SearchChannelType.VECTOR);
        when(channel.isEnabled(any(SearchContext.class))).thenReturn(true);
        when(channel.search(any(SearchContext.class))).thenAnswer(invocation -> SearchChannelResult.builder()
                .channelType(SearchChannelType.VECTOR)
                .channelName("VectorSearch")
                .chunks(List.of(
                        RetrievedChunk.builder().id("c-7day").text("自签收之日起 7 天内可申请换货").score(Float.NaN)
                                .docName("7天无理由退换政策.md").chunkIndex(3).collectionName("kb-after-sale").build(),
                        RetrievedChunk.builder().id("c-warranty").text("一年内享受免费保修").score(0.64F)
                                .docName("保修政策总则.md").chunkIndex(1).collectionName("kb-after-sale").build()))
                .build());
        RerankService rerankService = mock(RerankService.class);
        when(rerankService.rerank(anyString(), anyList(), anyInt())).thenAnswer(invocation -> {
            List<RetrievedChunk> input = invocation.getArgument(1);
            return List.of(input.get(0).toBuilder().rerankScore(0.9F).build());
        });
        RAGConfigProperties ragConfig = new RAGConfigProperties();
        ragConfig.setRerankEnabled(true);
        RetrievalEngine engine = engine(channel, new RerankPostProcessor(rerankService, ragConfig, new SearchChannelProperties()));
        Span tool = tracerProvider.get("test").spanBuilder("execute_tool search_knowledge").startSpan();
        List<String> ids;
        try (Scope ignored = tool.makeCurrent()) {
            ids = engine.retrieve(List.of(new SubQuestionIntent(WEAK, List.of()))).getContextChunks().stream()
                    .map(RetrievedChunk::getId).toList();
        } finally {
            tool.end();
        }
        verify(rerankService, times(1)).rerank(anyString(), anyList(), anyInt());
        return ids;
    }

    /**
     * capture-content 关掉时只记条数，子题、意图、库名与段的定位信息一样都不上报
     */
    @Test
    void shouldRecordNoContentWhenCaptureIsOff() {
        runKnowledgeSearch();

        assertThat(exported).isNotEmpty().allSatisfy(span -> {
            assertThat(span.getAttributes().get(INPUT)).as(span.getName()).isNull();
            assertThat(span.getAttributes().get(OUTPUT)).as(span.getName()).isNull();
        });
    }

    private void runKnowledgeSearch() {
        IntentResolver intentResolver = new IntentResolver(classifier(), pools.intentClassifyExecutor());
        RetrievalEngine engine = engine();
        Span tool = tracerProvider.get("test").spanBuilder("execute_tool search_knowledge").startSpan();
        try (Scope ignored = tool.makeCurrent()) {
            List<SubQuestionIntent> subIntents = KnowledgeSearchSpans.trace(KnowledgeSearchSpans.Stage.INTENT_RESOLVE,
                    () -> intentResolver.resolve(new RewriteResult(BROKEN + WEAK, List.of(BROKEN, WEAK))));
            engine.retrieve(subIntents);
        } finally {
            tool.end();
        }
    }

    /**
     * 第一道题模型返回无法解析的正文，第二道只给出一个 0.38 分的候选；调用经 infra-ai 建 generation，与生产一样
     */
    private DefaultIntentClassifier classifier() {
        LLMService llmService = mock(LLMService.class);
        when(llmService.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            String reply = request.getMessages().stream().anyMatch(message -> message.getContent().contains(BROKEN))
                    ? "这是一个关于耳机售后的问题。"
                    : "[{\"id\":\"kb-return\",\"score\":" + weakScore + "}]";
            return ModelGenerationSpans.trace(ModelCapability.CHAT, "bailian", "qwen3.8-27b",
                    () -> reply);
        });
        IntentTreeCacheManager cache = mock(IntentTreeCacheManager.class);
        when(cache.getIntentTreeFromCache()).thenReturn(List.of(IntentNode.builder().id("kb-return").name("退换货政策")
                .fullPath("售后服务 > 退换货政策").kind(IntentKind.KB).collectionName("kb-after-sale").build()));
        PromptTemplateLoader prompts = mock(PromptTemplateLoader.class);
        when(prompts.render(anyString(), anyMap())).thenReturn("system-prompt");
        return new DefaultIntentClassifier(llmService, mock(IntentNodeMapper.class), prompts, cache,
                new OrchestrationProperties());
    }

    private RetrievalEngine engine() {
        return engine(vectorChannel(), rerank());
    }

    private RetrievalEngine engine(SearchChannel channel, RerankPostProcessor rerank) {
        KbCollectionProvider collections = mock(KbCollectionProvider.class);
        when(collections.listActiveCollections()).thenReturn(List.of("kb-after-sale"));
        SearchChannelProperties properties = new SearchChannelProperties();
        MultiChannelRetrievalEngine multiChannel = new MultiChannelRetrievalEngine(
                List.of(channel),
                List.of(rerank),
                new RetrievalScopeResolver(properties, collections),
                pools.ragRetrievalExecutor(),
                properties);
        return new RetrievalEngine(properties, mock(ContextFormatter.class), mock(PromptTemplateLoader.class),
                multiChannel, pools.ragContextExecutor());
    }

    private SearchChannel vectorChannel() {
        SearchChannel channel = mock(SearchChannel.class);
        when(channel.getName()).thenReturn("VectorSearch");
        when(channel.getType()).thenReturn(SearchChannelType.VECTOR);
        when(channel.isEnabled(any(SearchContext.class))).thenReturn(true);
        when(channel.search(any(SearchContext.class))).thenAnswer(invocation -> SearchChannelResult.builder()
                .channelType(SearchChannelType.VECTOR)
                .channelName("VectorSearch")
                .chunks(List.of(
                        RetrievedChunk.builder().id("c-7day").text("自签收之日起 7 天内可申请换货").score(0.81F)
                                .docName("7天无理由退换政策.md").chunkIndex(3).collectionName("kb-after-sale").build(),
                        RetrievedChunk.builder().id("c-warranty").text("一年内享受免费保修").score(0.64F)
                                .docName("保修政策总则.md").chunkIndex(1).collectionName("kb-after-sale").build()))
                .build());
        return channel;
    }

    private RerankPostProcessor rerank() {
        RerankService rerankService = mock(RerankService.class);
        when(rerankService.rerank(anyString(), anyList(), anyInt())).thenAnswer(invocation -> {
            List<RetrievedChunk> input = invocation.getArgument(1);
            return input.stream().map(chunk -> chunk.toBuilder().rerankScore(0.9F).build()).toList();
        });
        RAGConfigProperties ragConfig = new RAGConfigProperties();
        ragConfig.setRerankEnabled(true);
        return new RerankPostProcessor(rerankService, ragConfig, new SearchChannelProperties());
    }

    private SpanData spanWithInput(String namePrefix, String fragment) {
        return exported.stream()
                .filter(span -> span.getName().startsWith(namePrefix))
                .filter(span -> String.valueOf(span.getAttributes().get(INPUT)).contains(fragment))
                .findFirst()
                .orElseThrow(() -> new AssertionError("找不到输入含「" + fragment + "」的 " + namePrefix + " 节点"));
    }

    private List<SpanData> childrenOf(SpanData parent) {
        return exported.stream().filter(span -> parent.getSpanId().equals(span.getParentSpanId())).toList();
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
