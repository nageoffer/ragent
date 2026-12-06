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

import com.nageoffer.ai.ragent.agent.confirm.AgentConfirmPreviews;
import com.nageoffer.ai.ragent.agent.dto.AgentConfirmField;
import com.nageoffer.ai.ragent.agent.tool.AgentMcpClients.RemoteTool;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpMeta;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 确认卡预览：声明了预览的写工具在弹卡前预览一次，取到就补进卡片，取不到就拒绝本次调用
 */
class McpToolProxyPreviewTest {

    private static final String TOOL_ID = "pay_order";
    private static final Map<String, Object> INPUT = Map.of("orderNo", "2129155694643208194");

    private McpClientWrapper client;
    private AgentConfirmPreviews previews;
    private RuntimeContext runtime;

    @BeforeEach
    void setUp() {
        client = mock(McpClientWrapper.class);
        when(client.getName()).thenReturn("default");
        previews = new AgentConfirmPreviews();
        runtime = RuntimeContext.builder()
                .userId("2001")
                .put(McpMeta.class, new McpMeta(AgentMcpMeta.ofUser("2001")))
                .put(AgentConfirmPreviews.RUNTIME_CONTEXT_KEY, previews)
                .build();
    }

    @Test
    void shouldAskWithPreviewFieldsAndPassPreviewFlag() {
        when(client.callTool(eq(TOOL_ID), anyMap(), anyMap())).thenReturn(Mono.just(text(
                "{\"fields\":[{\"label\":\"应付金额\",\"value\":\"9499.00\"},{\"label\":\"订单状态\",\"value\":\"待支付\"}]}")));

        assertThat(check(proxy(true)).getBehavior()).isEqualTo(PermissionBehavior.ASK);
        assertThat(previews.fieldsOf(TOOL_ID, INPUT))
                .extracting(AgentConfirmField::getName, AgentConfirmField::getLabel, AgentConfirmField::getValue)
                .containsExactly(tuple("preview.1", "应付金额", "9499.00"), tuple("preview.2", "订单状态", "待支付"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> meta = ArgumentCaptor.forClass(Map.class);
        verify(client).callTool(eq(TOOL_ID), eq(INPUT), meta.capture());
        assertThat(meta.getValue())
                .containsEntry(AgentMcpMeta.USER_ID_KEY, "2001")
                .containsEntry(AgentMcpMeta.CONFIRM_PREVIEW_KEY, true);
    }

    @Test
    void shouldDenyWhenPreviewFailsOrIsMalformed() {
        when(client.callTool(eq(TOOL_ID), anyMap(), anyMap()))
                .thenReturn(Mono.error(new IllegalStateException("connection refused")))
                .thenReturn(Mono.just(text("{\"fields\":[]}")))
                .thenReturn(Mono.just(CallToolResult.builder()
                        .content(List.of(new TextContent("下单失败，请稍后重试"))).isError(true).build()));

        for (int i = 0; i < 3; i++) {
            PermissionDecision decision = check(proxy(true));
            assertThat(decision.getBehavior()).isEqualTo(PermissionBehavior.DENY);
            assertThat(decision.getMessage()).isEqualTo(McpToolProxy.PREVIEW_FAILED_REASON);
        }
        assertThat(previews.failed(TOOL_ID, INPUT)).isTrue();
        assertThat(previews.fieldsOf(TOOL_ID, INPUT)).isEmpty();
    }

    @Test
    void shouldAskWithoutPreviewWhenToolDoesNotDeclareIt() {
        assertThat(check(proxy(false)).getBehavior()).isEqualTo(PermissionBehavior.ASK);
        verify(client, never()).callTool(eq(TOOL_ID), anyMap(), anyMap());
    }

    private PermissionDecision check(McpToolProxy proxy) {
        return proxy.checkPermissions(INPUT, null)
                .contextWrite(ctx -> ctx.put(AgentBase.RUNTIME_CONTEXT_KEY, runtime))
                .block();
    }

    private McpToolProxy proxy(boolean previewable) {
        Tool.Builder definition = Tool.builder()
                .name(TOOL_ID)
                .description("支付订单")
                .inputSchema(new JsonSchema("object", Map.of(), List.of(), null, null, null));
        if (previewable) {
            definition.meta(Map.of(AgentMcpMeta.CONFIRM_PREVIEW_KEY, true));
        }
        return new McpToolProxy(McpToolBinding.of(TOOL_ID, "支付订单", "支付订单", true,
                new RemoteTool(definition.build(), client)));
    }

    private static CallToolResult text(String json) {
        return CallToolResult.builder().content(List.of(new TextContent(json))).isError(false).build();
    }
}
