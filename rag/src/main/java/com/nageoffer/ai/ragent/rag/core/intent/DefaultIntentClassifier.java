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

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nageoffer.ai.ragent.infra.util.LLMResponseCleaner;
import com.nageoffer.ai.ragent.infra.util.LogSafe;
import com.nageoffer.ai.ragent.rag.config.OrchestrationMode;
import com.nageoffer.ai.ragent.rag.config.OrchestrationProperties;
import com.nageoffer.ai.ragent.rag.dao.entity.IntentNodeDO;
import com.nageoffer.ai.ragent.rag.dao.mapper.IntentNodeMapper;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.INTENT_CLASSIFIER_PROMPT_PATH;

/**
 * LLM 树形意图分类器（串行实现）
 * <p>
 * 将当前编排模式可用的意图节点一次性发送给 LLM 进行识别打分，适用于意图数量较少的场景
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DefaultIntentClassifier implements IntentClassifier, IntentNodeRegistry {

    private final LLMService llmService;
    private final IntentNodeMapper intentNodeMapper;
    private final PromptTemplateLoader promptTemplateLoader;
    private final IntentTreeCacheManager intentTreeCacheManager;
    private final OrchestrationProperties orchestrationProperties;

    /**
     * 从Redis加载意图树并构建内存结构
     * 每次调用都会重新从Redis读取，确保数据是最新的
     */
    private IntentTreeData loadIntentTreeData() {
        // 1. 从Redis读取（如果不存在会自动从数据库加载）
        List<IntentNode> roots = intentTreeCacheManager.getIntentTreeFromCache();

        // 2. 如果Redis也没有，从数据库加载并缓存
        if (CollUtil.isEmpty(roots)) {
            roots = loadIntentTreeFromDB();
            if (!roots.isEmpty()) {
                intentTreeCacheManager.saveIntentTreeToCache(roots);
            }
        }

        // 3. 构建内存结构（临时使用）
        if (CollUtil.isEmpty(roots)) {
            return new IntentTreeData(List.of(), List.of(), Map.of());
        }

        List<IntentNode> allNodes = flatten(roots);
        List<IntentNode> leafNodes = allNodes.stream()
                .filter(IntentNode::isLeaf)
                .collect(Collectors.toList());
        Map<String, IntentNode> id2Node = allNodes.stream()
                .collect(Collectors.toMap(IntentNode::getId, n -> n));

        log.debug("意图树数据加载完成, 总节点数: {}, 叶子节点数: {}", allNodes.size(), leafNodes.size());

        return new IntentTreeData(allNodes, leafNodes, id2Node);
    }

    @Override
    public IntentNode getNodeById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        IntentTreeData data = loadIntentTreeData();
        return data.id2Node.get(id);
    }

    @Override
    public List<IntentNode> listClassifiableNodes() {
        IntentTreeData data = loadIntentTreeData();
        if (data.leafNodes.isEmpty()) {
            return List.of();
        }
        // Agent 的知识库工具只识别 KB，Workflow 额外保留 SYSTEM 应答
        return data.leafNodes.stream()
                .filter(node -> node.isKB()
                        || (orchestrationProperties.getMode() == OrchestrationMode.WORKFLOW && node.isSystem()))
                .toList();
    }

    @Override
    public List<IntentNode> listMcpToolNodes() {
        return loadIntentTreeData().leafNodes.stream()
                .filter(IntentNode::isMCP)
                .filter(node -> node.getMcpToolId() != null && !node.getMcpToolId().isBlank())
                .sorted(Comparator.comparing(IntentNode::getId))
                .toList();
    }

    /**
     * 意图树数据结构（临时对象，不持久化）
     */
    private record IntentTreeData(
            List<IntentNode> allNodes,
            List<IntentNode> leafNodes,
            Map<String, IntentNode> id2Node
    ) {
    }

    private List<IntentNode> flatten(List<IntentNode> roots) {
        List<IntentNode> result = new ArrayList<>();
        Deque<IntentNode> stack = new ArrayDeque<>(roots);
        while (!stack.isEmpty()) {
            IntentNode n = stack.pop();
            result.add(n);
            if (n.getChildren() != null) {
                for (IntentNode child : n.getChildren()) {
                    stack.push(child);
                }
            }
        }
        return result;
    }

    /**
     * 对所有"叶子分类节点"做意图识别，由 LLM 输出每个分类的 score
     * - 返回结果已按 score 从高到低排序
     */
    @Override
    public List<NodeScore> classifyTargets(String question) {
        List<IntentNode> candidates = listClassifiableNodes();
        if (candidates.isEmpty()) {
            log.debug("当前编排模式没有可用意图叶子节点，跳过 LLM 意图识别, mode={}",
                    orchestrationProperties.getMode());
            return List.of();
        }
        Map<String, IntentNode> candidateById = candidates.stream()
                .collect(Collectors.toMap(IntentNode::getId, node -> node));

        String systemPrompt = buildPrompt(candidates);
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(
                        ChatMessage.system(systemPrompt),
                        ChatMessage.user(question)
                ))
                .temperature(0.1D)
                .topP(0.3D)
                .thinking(false)
                // 只靠提示词约束时，模型偶尔先写分析或直接回答用户问题，解析不成 JSON；由服务端约束只出 JSON 对象
                .jsonOutput(true)
                .build();

        // 标准档调用；调用失败或 JSON 非法均返回空意图（下游把空意图当作"无意图"兜底）
        long startAt = System.currentTimeMillis();
        String raw;
        try {
            raw = llmService.chat(request);
        } catch (Exception e) {
            log.warn("LLM 意图识别降级为空意图, 候选数={}, 耗时={}ms",
                    candidates.size(), System.currentTimeMillis() - startAt, e);
            KnowledgeSearchSpans.markFailed(e);
            return List.of();
        }
        List<NodeScore> scores;
        try {
            scores = parseScores(raw, candidateById);
        } catch (Exception e) {
            log.warn("LLM 意图识别降级为空意图, 原因=PARSE_ERROR, 候选数={}, 耗时={}ms, 原始响应: {}",
                    candidates.size(), System.currentTimeMillis() - startAt, LogSafe.preview(raw), e);
            KnowledgeSearchSpans.markFailed(e);
            return List.of();
        }
        return scores;
    }

    /**
     * 解析意图打分，同一 id 只留最高分，按 score 降序返回
     */
    private List<NodeScore> parseScores(String raw, Map<String, IntentNode> candidateById) {
        // 移除可能的 markdown 代码块标记
        String cleanedRaw = LLMResponseCleaner.stripMarkdownCodeFence(raw);
        JsonElement root = JsonParser.parseString(cleanedRaw);
        JsonArray arr;
        if (root.isJsonArray()) {
            arr = root.getAsJsonArray();
        } else if (root.isJsonObject() && root.getAsJsonObject().has("results")) {
            // JSON 模式只能输出对象，提示词要求结果放在 results 里；直接给数组的也照收
            arr = root.getAsJsonObject().getAsJsonArray("results");
        } else {
            throw new IllegalArgumentException("LLM 返回了非预期的 JSON 格式");
        }

        Map<String, NodeScore> bestById = new LinkedHashMap<>();
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();

            if (!obj.has("id") || !obj.has("score")) continue;

            String id = obj.get("id").getAsString();
            IntentNode node = candidateById.get(id);
            if (node == null) {
                log.warn("LLM 返回了未知或当前模式不可用的意图节点 ID: {}, 已跳过", id);
                continue;
            }

            bestById.merge(id, new NodeScore(node, obj.get("score").getAsDouble()),
                    (kept, current) -> kept.getScore() >= current.getScore() ? kept : current);
        }

        List<NodeScore> scores = new ArrayList<>(bestById.values());
        scores.sort(Comparator.comparingDouble(NodeScore::getScore).reversed());

        return scores;
    }

    /**
     * 构造给 LLM 的 Prompt：
     * - 列出当前编排模式可用的【候选叶子节点】的 id / 路径 / 描述 / 示例问题
     * - 要求 LLM 只在这些 id 中选择，输出 JSON 对象：{"results": [{"id": "...", "score": 0.9, "reason": "..."}]}
     * - 特别强调：如果问题里只提到 "OA系统"，不要选 "保险系统" 的分类
     * - 每个节点都带 type 标识，模板据此区分知识库检索和系统交互
     */
    private String buildPrompt(List<IntentNode> leafNodes) {
        StringBuilder sb = new StringBuilder();

        for (IntentNode node : leafNodes) {
            sb.append("- id=").append(node.getId()).append("\n");
            sb.append("  path=").append(node.getFullPath()).append("\n");
            sb.append("  description=").append(node.getDescription()).append("\n");

            sb.append(node.isSystem() ? "  type=SYSTEM\n" : "  type=KB\n");

            if (node.getExamples() != null && !node.getExamples().isEmpty()) {
                sb.append("  examples=");
                sb.append(String.join(" / ", node.getExamples()));
                sb.append("\n");
            }
            sb.append("\n");
        }

        return promptTemplateLoader.render(
                INTENT_CLASSIFIER_PROMPT_PATH,
                Map.of("intent_list", sb.toString())
        );
    }

    private List<IntentNode> loadIntentTreeFromDB() {
        // 1. 查出所有未删除且已启用的节点（扁平结构）
        List<IntentNodeDO> intentNodeDOList = intentNodeMapper.selectList(
                Wrappers.lambdaQuery(IntentNodeDO.class)
                        .eq(IntentNodeDO::getDeleted, 0)
                        .eq(IntentNodeDO::getEnabled, 1)
        );

        if (intentNodeDOList.isEmpty()) {
            return List.of();
        }

        // 2. DO -> IntentNode（第一遍：先把所有节点建出来，放到 map 里）
        Map<String, IntentNode> id2Node = new HashMap<>();
        for (IntentNodeDO each : intentNodeDOList) {
            IntentNode node = BeanUtil.toBean(each, IntentNode.class);
            // 数据库中的 code 映射到 IntentNode 的 id/parentId
            node.setId(each.getIntentCode());
            node.setParentId(each.getParentCode());
            node.setMcpToolId(each.getMcpToolId());
            node.setRequireConfirm(Objects.equals(each.getRequireConfirm(), 1));
            node.setExamples(parseExamples(each.getExamples()));
            if (CollUtil.isEmpty(each.getCollectionNames())) {
                node.setCollectionNames(
                        each.getCollectionName() == null || each.getCollectionName().isBlank()
                                ? List.of()
                                : List.of(each.getCollectionName())
                );
            }
            // 确保 children 不为 null（避免后面 add NPE）
            if (node.getChildren() == null) {
                node.setChildren(new ArrayList<>());
            }
            id2Node.put(node.getId(), node);
        }

        // 3. 第二遍：根据 parentId 组装 parent -> children
        List<IntentNode> roots = new ArrayList<>();
        for (IntentNode node : id2Node.values()) {
            String parentId = node.getParentId();
            if (parentId == null || parentId.isBlank()) {
                // 没有 parentId，当作根节点
                roots.add(node);
                continue;
            }

            IntentNode parent = id2Node.get(parentId);
            if (parent == null) {
                // 找不到父节点，兜底也当作根节点，避免节点丢失
                roots.add(node);
                continue;
            }

            // 追加到父节点的 children
            if (parent.getChildren() == null) {
                parent.setChildren(new ArrayList<>());
            }
            parent.getChildren().add(node);
        }

        // 4. 填充 fullPath
        fillFullPath(roots, null);

        return roots;
    }

    /**
     * examples 在库里是 GSON 序列化后的 JSON 数组文本
     * BeanUtil 只会去掉方括号再按英文逗号切分，元素两侧的引号会原样进到意图识别提示词里
     */
    private List<String> parseExamples(String examples) {
        if (examples == null || examples.isBlank()) {
            return List.of();
        }
        try {
            JsonElement root = JsonParser.parseString(examples);
            if (!root.isJsonArray()) {
                log.warn("意图节点 examples 不是 JSON 数组, 原始值: {}", LogSafe.preview(examples));
                return List.of();
            }
            List<String> result = new ArrayList<>();
            for (JsonElement el : root.getAsJsonArray()) {
                if (el.isJsonPrimitive()) {
                    result.add(el.getAsString());
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("意图节点 examples 解析失败, 原始值: {}", LogSafe.preview(examples), e);
            return List.of();
        }
    }

    /**
     * 填充 fullPath 字段，效果类似：
     * - 集团信息化
     * - 集团信息化 > 人事
     * - 业务系统 > OA系统 > 系统介绍
     */
    private void fillFullPath(List<IntentNode> nodes, IntentNode parent) {
        if (nodes == null) return;

        for (IntentNode node : nodes) {
            if (parent == null) {
                node.setFullPath(node.getName());
            } else {
                node.setFullPath(parent.getFullPath() + " > " + node.getName());
            }

            if (node.getChildren() != null && !node.getChildren().isEmpty()) {
                fillFullPath(node.getChildren(), node);
            }
        }
    }
}
