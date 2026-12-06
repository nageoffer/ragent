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

package com.nageoffer.ai.ragent.agent.tool;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.nageoffer.ai.ragent.agent.confirm.AgentConfirmPreviews;
import com.nageoffer.ai.ragent.agent.dto.AgentConfirmField;
import com.nageoffer.ai.ragent.agent.skill.AgentSkillMaskingMiddleware;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import com.nageoffer.ai.ragent.agent.trace.AgentToolBodyTracer;
import com.nageoffer.ai.ragent.framework.cancellation.TaskCancellation;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpContentConverter;
import io.agentscope.core.tool.mcp.McpMeta;
import io.agentscope.core.tool.mcp.McpTool;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 代理远程 MCP 工具调用，复用 AgentScope 的连接、Schema 与结果转换，并补充本项目的执行规则
 */
@Slf4j
public class McpToolProxy extends McpTool {

    private static final String CALL_FAILED_MESSAGE = "工具调用失败，请稍后重试";
    private static final String MASKED_TOOL_MESSAGE = "该工具尚未解锁。请根据当前任务，从 load_skill 的技能清单中选择并加载对应手册，再调用此工具。";
    /**
     * 确认卡预览取不到时拒绝本次调用的原因，模型看到的文案由 AgentConfirmDenialMiddleware 改写
     */
    public static final String PREVIEW_FAILED_REASON = "确认卡预览未取到";
    private static final Duration PREVIEW_TIMEOUT = Duration.ofSeconds(5);
    private final boolean needsConfirm;
    private final boolean previewable;
    private final McpClientWrapper client;

    public McpToolProxy(McpToolBinding binding) {
        super(binding.toolId(), binding.description(), binding.inputSchema(),
                binding.remote().definition().outputSchema(), binding.remote().client(), null,
                binding.remote().client().getName(), binding.readOnly());
        this.needsConfirm = binding.needsConfirm();
        Map<String, Object> declared = binding.remote().definition().meta();
        this.previewable = declared != null && Boolean.TRUE.equals(declared.get(AgentMcpMeta.CONFIRM_PREVIEW_KEY));
        this.client = binding.remote().client();
    }

    @Override
    public Mono<PermissionDecision> checkPermissions(Map<String, Object> toolInput, PermissionContextState context) {
        return Mono.deferContextual(view -> {
            RuntimeContext runtime = view.getOrDefault(AgentBase.RUNTIME_CONTEXT_KEY, null);
            boolean ask = needsConfirm && !(runtime != null && isMasked(runtime));
            AgentConfirmPreviews previews = ask && previewable ? AgentConfirmPreviews.from(runtime) : null;
            if (previews != null) {
                return previewThenAsk(toolInput, runtime, previews);
            }
            return Mono.just(ask
                    ? PermissionDecision.ask("该操作执行前需要你确认")
                    : PermissionDecision.allow("该工具无需执行前确认"));
        });
    }

    /**
     * 声明了预览的写工具：弹卡前预览一次，取到就补进卡片再问用户，取不到就拒绝本次调用
     */
    private Mono<PermissionDecision> previewThenAsk(Map<String, Object> toolInput, RuntimeContext runtime,
                                                    AgentConfirmPreviews previews) {
        return preview(toolInput, runtime)
                .map(fields -> {
                    previews.record(getName(), toolInput, fields);
                    return PermissionDecision.ask("该操作执行前需要你确认");
                })
                // 预览没取到就不弹一张缺金额的卡：拒绝本次调用，不绕过确认继续办理
                .onErrorResume(e -> {
                    if (TaskCancellation.isCancellation(e)) {
                        return Mono.error(e);
                    }
                    log.warn("确认卡预览失败, toolId={}: {}", getName(), e.getMessage());
                    previews.markFailed(getName(), toolInput);
                    return Mono.just(PermissionDecision.deny(PREVIEW_FAILED_REASON));
                });
    }

    /**
     * 带预览标记调用同一个 MCP 工具，服务端只核对与计价、不写库，返回卡片要追加的「标签：值」
     * <p>
     * 不经模型的工具调用流程，不产生工具块与工具调用记录
     */
    private Mono<List<AgentConfirmField>> preview(Map<String, Object> toolInput, RuntimeContext runtime) {
        Map<String, Object> meta = new HashMap<>(Optional.ofNullable(runtime.get(McpMeta.class))
                .map(McpMeta::entries)
                .orElseGet(Map::of));
        meta.put(AgentMcpMeta.CONFIRM_PREVIEW_KEY, true);
        return Mono.defer(() -> client.callTool(getName(), toolInput == null ? Map.of() : toolInput, meta))
                .timeout(PREVIEW_TIMEOUT)
                .map(McpToolProxy::previewFields);
    }

    /**
     * 解析预览回执 {"fields":[{"label","value"}]}；出错、为空或格式不对都按没取到处理
     */
    static List<AgentConfirmField> previewFields(CallToolResult result) {
        if (result == null || Boolean.TRUE.equals(result.isError()) || result.content() == null) {
            throw new IllegalStateException("预览回执为错误或为空");
        }
        String text = result.content().stream()
                .filter(TextContent.class::isInstance)
                .map(content -> ((TextContent) content).text())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("预览回执没有文本"));
        JSONArray rows = JSONUtil.parseObj(text).getJSONArray("fields");
        if (rows == null || rows.isEmpty()) {
            throw new IllegalStateException("预览回执没有字段");
        }
        List<AgentConfirmField> fields = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String label = row.getStr("label");
            String value = row.getStr("value");
            if (label == null || label.isBlank() || value == null) {
                throw new IllegalStateException("预览字段缺标签或取值");
            }
            fields.add(AgentConfirmField.builder().name("preview." + (i + 1)).label(label).value(value).build());
        }
        return fields;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Optional<RuntimeContext> context = Optional.ofNullable(param.getRuntimeContext());
        if (context.map(this::isMasked).orElse(false)) {
            String callId = Optional.ofNullable(param.getToolUseBlock())
                    .map(ToolUseBlock::getId)
                    .orElse(null);
            AgentToolExecutionFacts facts = AgentToolExecutionFacts.from(param.getRuntimeContext());
            if (facts != null) {
                facts.markShortCircuit(callId, AgentToolExecutionFacts.SHORT_CIRCUIT_MASKED, null);
            }
            return Mono.just(ToolResultBlock.builder()
                    .id(callId)
                    .name(getName())
                    .output(TextBlock.builder().text(MASKED_TOOL_MESSAGE).build())
                    .state(ToolResultState.ERROR)
                    .build());
        }
        return AgentToolBodyTracer.trace(this, param, () -> {
            Map<String, Object> meta = context.map(ctx -> ctx.get(McpMeta.class))
                    .map(McpMeta::entries)
                    .orElseGet(Map::of);
            return Mono.defer(() -> client.callTool(getName(), param.getInput(), meta))
                    .map(McpContentConverter::convertCallToolResult)
                    .map(result -> result.getState() == ToolResultState.RUNNING
                            ? result.withState(ToolResultState.SUCCESS) : result)
                    .onErrorResume(e -> {
                        if (TaskCancellation.isCancellation(e)) {
                            return Mono.just(ToolResultBlock.text("用户已停止，本次工具调用未完成")
                                    .withState(ToolResultState.INTERRUPTED));
                        }
                        log.error("MCP 工具调用异常, toolId={}", getName(), e);
                        return Mono.just(ToolResultBlock.error(CALL_FAILED_MESSAGE));
                    });
        });
    }

    private boolean isMasked(RuntimeContext context) {
        Object masked = context.get(AgentSkillMaskingMiddleware.MASKED_TOOLS_ATTRIBUTE);
        return masked instanceof Set<?> tools && tools.contains(getName());
    }
}
