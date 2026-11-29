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

package com.nageoffer.ai.ragent.rag.core.intent;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.map.MapBuilder;
import cn.hutool.json.JSONUtil;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.IntStream;

import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.INTENT_MIN_SCORE;
import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.MAX_INTENT_COUNT;
import static com.nageoffer.ai.ragent.rag.enums.IntentKind.SYSTEM;

@Slf4j
@Service
@RequiredArgsConstructor
public class IntentResolver {

    private final IntentClassifier intentClassifier;
    private final Executor intentClassifyExecutor;

    @RagTraceNode(name = "intent-resolve", type = "INTENT")
    public List<SubQuestionIntent> resolve(RewriteResult rewriteResult) {
        List<String> subQuestions = CollUtil.isNotEmpty(rewriteResult.subQuestions())
                ? rewriteResult.subQuestions()
                : List.of(rewriteResult.rewrittenQuestion());
        // 每道题一个节点：分类失败的标记、模型调用与识别结果都落在这道题自己身上，并行时也分得清
        List<CompletableFuture<SubQuestionIntent>> tasks = IntStream.range(0, subQuestions.size())
                .mapToObj(index -> CompletableFuture.supplyAsync(
                        () -> {
                            String q = subQuestions.get(index);
                            try {
                                return new SubQuestionIntent(q, KnowledgeSearchSpans.trace("classify #" + (index + 1), () -> {
                                    KnowledgeSearchSpans.input(() -> q);
                                    List<NodeScore> retained = classifyIntents(q);
                                    KnowledgeSearchSpans.output(() -> KnowledgeSearchSpans.intents(retained));
                                    return retained;
                                }));
                            } catch (Exception e) {
                                log.error("子问题意图分类失败，降级为空意图，question：{}", q, e);
                                return new SubQuestionIntent(q, List.of());
                            }
                        },
                        intentClassifyExecutor
                ))
                .toList();
        return tasks.stream()
                .map(CompletableFuture::join)
                .toList();
    }

    public List<NodeScore> mergeKbIntents(List<SubQuestionIntent> subIntents) {
        List<NodeScore> kbIntents = new ArrayList<>();
        for (SubQuestionIntent si : subIntents) {
            kbIntents.addAll(NodeScoreFilters.kb(si.nodeScores()));
        }
        return kbIntents;
    }

    public boolean isSystemOnly(List<NodeScore> nodeScores) {
        return nodeScores.size() == 1
                && nodeScores.get(0).getNode() != null
                && nodeScores.get(0).getNode().getKind() == SYSTEM;
    }

    private List<NodeScore> classifyIntents(String question) {
        List<NodeScore> scores = intentClassifier.classifyTargets(question);
        List<NodeScore> retained = scores.stream()
                .filter(ns -> ns.getScore() >= INTENT_MIN_SCORE)
                .limit(MAX_INTENT_COUNT)
                .toList();
        log.info("用户问题：{}，保留节点数：{}，意图节点明细：\n{}",
                question,
                retained.size(),
                JSONUtil.toJsonPrettyStr(
                        retained.stream().map(ns -> MapBuilder.<String, Object>create(true)
                                .put("id", ns.getNode().getId())
                                .put("path", ns.getNode().getFullPath())
                                .put("score", ns.getScore())
                                .build()).toList()
                )
        );
        return retained;
    }
}
