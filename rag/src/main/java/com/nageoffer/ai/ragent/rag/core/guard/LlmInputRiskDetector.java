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

package com.nageoffer.ai.ragent.rag.core.guard;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.enums.Tier;
import com.nageoffer.ai.ragent.infra.model.ModelSelector;
import com.nageoffer.ai.ragent.infra.model.ModelTarget;
import com.nageoffer.ai.ragent.infra.util.LLMResponseCleaner;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.INPUT_RISK_REVIEW_PROMPT_PATH;

/**
 * 大模型输入审核：规则作系统消息，待审数据（{@link InputRiskPayload}）作用户消息
 */
@Slf4j
@RequiredArgsConstructor
public class LlmInputRiskDetector implements InputRiskDetector {

    /**
     * 通常只输出 {"risks":[...]}，十个 token 以内；JSON 模式只保证合法、不限字段，qwen4 偶尔附一段理由，实测最长 96 个 token
     * 截断会得到非法 JSON，按故障处理，所以给足余量
     */
    private static final int MAX_TOKENS = 300;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LLMService llmService;
    private final ModelSelector modelSelector;
    private final PromptTemplateLoader promptTemplateLoader;

    @Override
    public Set<InputRisk> detect(String question, Supplier<Optional<PreviousTurn>> previousTurn) {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(
                        ChatMessage.system(promptTemplateLoader.load(INPUT_RISK_REVIEW_PROMPT_PATH)),
                        ChatMessage.user(InputRiskPayload.render(question, previousTurn.get().orElse(null)))))
                .temperature(0D)
                .maxTokens(MAX_TOKENS)
                .thinking(false)
                // 只靠提示词约束时，qwen4 偶尔先写一段分析再给结论，整段解析不成 JSON；由服务端约束只出 JSON
                .jsonOutput(true)
                .build();
        // fast 档首选 qwen-flash 会把询问规则和后果的正常咨询判成违规（实网回放每句 10 次误拦 1–5 次），
        // standard 档首选 qwen4 回放无误判；fast 档另有检索改写、入库加工等共用，不整档换模型
        String raw = llmService.chat(request, Tier.STANDARD);
        try {
            return parse(raw);
        } catch (IllegalStateException firstError) {
            return retry(request, raw, firstError);
        }
    }

    private Set<InputRisk> retry(ChatRequest request, String firstRaw, IllegalStateException firstError) {
        List<ModelTarget> candidates = modelSelector == null
                ? List.of()
                : modelSelector.selectChatCandidates(false, Tier.STANDARD);
        ModelTarget primary = CollUtil.get(candidates, 0);
        ModelTarget backup = CollUtil.get(candidates, 1);
        String firstModel = describeModel(primary);
        String retryModel = backup != null ? describeModel(backup) : firstModel;
        String retryMode = backup != null ? "切换备用模型重试" : "沿用原模型重试";
        log.warn("输入审核响应解析失败，准备{}。首选模型：{}，失败原因：{}，响应长度：{}，重试模型：{}",
                retryMode, firstModel, firstError.getMessage(), StrUtil.length(firstRaw), retryModel);

        String retryRaw;
        try {
            retryRaw = backup != null
                    ? llmService.chat(request, Tier.STANDARD, backup.id())
                    : llmService.chat(request, Tier.STANDARD);
        } catch (RuntimeException e) {
            log.warn("输入审核重试失败。重试情况：{}调用异常，首选模型：{}，重试模型：{}，失败原因：{}，最终审核结果：审核失败",
                    retryMode, firstModel, retryModel, StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName()));
            throw e;
        }
        try {
            Set<InputRisk> risks = parse(retryRaw);
            log.warn("输入审核重试成功。重试情况：{}，首选模型：{}，重试模型：{}，响应长度：{}，最终审核结果：{}",
                    retryMode, firstModel, retryModel, StrUtil.length(retryRaw), formatVerdict(risks));
            return risks;
        } catch (IllegalStateException retryError) {
            log.warn("输入审核重试失败。重试情况：{}，首选模型：{}，重试模型：{}，失败原因：{}，响应长度：{}，最终审核结果：审核失败",
                    retryMode, firstModel, retryModel, retryError.getMessage(), StrUtil.length(retryRaw));
            throw retryError;
        }
    }

    private static Set<InputRisk> parse(String raw) {
        if (StrUtil.isBlank(raw)) {
            throw new IllegalStateException("审核模型输出为空");
        }
        JsonNode risks;
        try {
            risks = MAPPER.readTree(LLMResponseCleaner.stripMarkdownCodeFence(raw)).path("risks");
        } catch (JsonProcessingException e) {
            // 不挂原异常：Jackson 的报错会带上模型输出片段
            throw new IllegalStateException("审核模型输出不是合法 JSON");
        }
        if (!risks.isArray()) {
            throw new IllegalStateException("审核模型输出缺少 risks 数组");
        }
        Set<InputRisk> result = EnumSet.noneOf(InputRisk.class);
        for (JsonNode risk : risks) {
            result.add(Arrays.stream(InputRisk.values())
                    .filter(candidate -> risk.isTextual() && candidate.name().equals(risk.asText()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("审核模型输出了未知风险类别")));
        }
        return result;
    }

    private static String describeModel(ModelTarget target) {
        if (target == null) {
            return "未知";
        }
        String model = target.candidate() == null ? null : target.candidate().getModel();
        return StrUtil.blankToDefault(model, StrUtil.blankToDefault(target.id(), "未知"));
    }

    private static String formatVerdict(Set<InputRisk> risks) {
        if (CollUtil.isEmpty(risks)) {
            return "已放行";
        }
        return "已被拦截（" + risks.stream().sorted().map(InputRisk::getDisplayName).collect(Collectors.joining("、")) + "）";
    }

}
