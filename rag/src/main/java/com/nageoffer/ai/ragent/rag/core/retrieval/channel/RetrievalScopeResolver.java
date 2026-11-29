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

package com.nageoffer.ai.ragent.rag.core.retrieval.channel;

import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScoreFilters;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 检索作用域解析器
 * <p>
 * 由引擎按子问题各算一次放进 {@link SearchContext}，各通道只读不判，
 * 避免同一子问题里向量走全局、关键词走定向这类作用域打架
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalScopeResolver {

    private final SearchChannelProperties properties;
    private final KbCollectionProvider kbCollectionProvider;

    /**
     * 解析单个子问题的检索作用域
     * <p>
     * 只看 KB 意图最高分：达到置信阈值才收窄，意图个数不参与判定——多一个低分意图不应让系统更准确
     */
    public RetrievalScope resolve(SubQuestionIntent subIntent) {
        List<String> activeCollections = kbCollectionProvider.listActiveCollections();
        List<NodeScore> kbIntents = extractKbIntents(subIntent);
        double topScore = kbIntents.stream().mapToDouble(NodeScore::getScore).max().orElse(0.0);

        if (kbIntents.isEmpty()) {
            log.info("未识别出有效 KB 意图，检索走全局作用域");
            return traced(subIntent, "no_qualified_intent", kbIntents, RetrievalScope.global(topScore, activeCollections));
        }
        double threshold = properties.getScope().getConfidenceThreshold();
        if (topScore < threshold) {
            log.info("KB 意图置信度过低（{} < {}），检索走全局作用域", topScore, threshold);
            return traced(subIntent, "below_threshold", kbIntents, RetrievalScope.global(topScore, activeCollections));
        }

        Set<String> bound = new LinkedHashSet<>(NodeScoreFilters.kbCollections(kbIntents));
        // 意图绑定与知识库表是两套数据，删库不回写意图节点：悬空库名对向量 / ES 只是查空库，
        // 图谱却会按库名匹配到已删库的图谱残留，故绑定集先与有效库求交
        Set<String> targets = new LinkedHashSet<>(bound);
        targets.retainAll(activeCollections);
        if (targets.isEmpty()) {
            log.warn("KB 意图绑定的知识库均已失效（{}），检索退化为全局作用域", bound);
            return traced(subIntent, "collections_inactive", kbIntents, RetrievalScope.global(topScore, activeCollections));
        }
        if (targets.size() < bound.size()) {
            bound.removeAll(targets);
            log.warn("KB 意图绑定中已失效的知识库（{}）不参与检索", bound);
        }
        List<String> supplement = activeCollections.stream()
                .filter(collection -> !targets.contains(collection))
                .toList();
        log.info("KB 意图置信度充足（{}），检索收窄到 {} 个命中库，补充范围 {} 个库", topScore, targets.size(), supplement.size());
        return traced(subIntent, "confident", kbIntents,
                new RetrievalScope(true, topScore, kbIntents, List.copyOf(targets), supplement));
    }

    private RetrievalScope traced(SubQuestionIntent subIntent, String reason, List<NodeScore> kbIntents,
                                  RetrievalScope scope) {
        KnowledgeSearchSpans.scope(subIntent.subQuestion(), reason, kbIntents,
                properties.getScope().getConfidenceThreshold(), scope);
        return scope;
    }

    /**
     * 提取达到最低分、真正绑定了 collection 且按意图节点去重的 KB 意图
     * <p>
     * 去重是必须的：同一节点被重复打分会产出多条 NodeScore，而三处取值都对条数敏感——
     * {@code topScore} 取最大分、向量定向深度取 {@code node.topK} 的最大值、归因按节点累加到同一 collection。
     * 取数本身是按 collection 并集单次查询，不按节点 fan-out（见 {@code VectorSearchChannel#retrieveDirected}）
     * <p>
     * 绑定为空的意图既检索不到东西，也不该拉高置信度判定
     */
    private List<NodeScore> extractKbIntents(SubQuestionIntent subIntent) {
        double minScore = properties.getScope().getMinIntentScore();
        return NodeScoreFilters.kb(subIntent.nodeScores(), minScore).stream()
                .filter(nodeScore -> !nodeScore.getNode().getEffectiveCollectionNames().isEmpty())
                .collect(Collectors.toMap(
                        nodeScore -> nodeScore.getNode().getId(),
                        nodeScore -> nodeScore,
                        // 同一节点保留最高分：分数只用于置信度判定，取最高才是该节点的真实命中强度
                        (left, right) -> left.getScore() >= right.getScore() ? left : right,
                        LinkedHashMap::new))
                .values().stream()
                .toList();
    }
}
