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

package com.nageoffer.ai.ragent.agent.confirm;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ReasoningInput;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 拒绝文案改写：用户取消、确认卡预览没取到各自改写，其他规则拒绝不动
 */
class AgentConfirmDenialMiddlewareTest {

    private static final Map<String, Object> PAY = Map.of("orderNo", "2129155694643208194");

    @Test
    void shouldRewriteOnlyPreviewFailedRuleDenial() {
        AgentConfirmPreviews previews = new AgentConfirmPreviews();
        previews.markFailed("pay_order", PAY);
        ReasoningInput input = new ReasoningInput(List.of(
                call("c-1", "pay_order", PAY), denied("c-1", "pay_order", "Permission denied by rules"),
                call("c-2", "cancel_order", Map.of("orderNo", "88235")),
                denied("c-2", "cancel_order", "Permission denied by rules"),
                call("c-3", "create_order", Map.of("items", List.of())),
                denied("c-3", "create_order", "Permission denied by user")), null, null);

        List<Msg> rebuilt = AgentConfirmDenialMiddleware.rewrite(
                AgentConfirmDenialMiddleware.rewritePreviewFailures(input, previews)).messages();

        assertThat(text(rebuilt.get(1))).startsWith("确认卡预览暂时不可用，本次未弹出确认卡，也未执行操作");
        assertThat(text(rebuilt.get(3))).isEqualTo("Permission denied by rules");
        assertThat(text(rebuilt.get(5))).startsWith("用户在确认卡片上点了取消");
    }

    @Test
    void shouldKeepInputWhenNothingToRewrite() {
        ReasoningInput input = new ReasoningInput(List.of(
                call("c-1", "pay_order", PAY), denied("c-1", "pay_order", "Permission denied by rules")), null, null);
        assertThat(AgentConfirmDenialMiddleware.rewritePreviewFailures(input, new AgentConfirmPreviews())).isSameAs(input);
        assertThat(AgentConfirmDenialMiddleware.rewritePreviewFailures(input, null)).isSameAs(input);
        assertThat(AgentConfirmDenialMiddleware.rewrite(input)).isSameAs(input);
    }

    @Test
    void shouldMatchPreviewKeyRegardlessOfMapOrder() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("items", List.of(Map.of("skuCode", "MJT74CH/A", "quantity", 1)));
        first.put("couponCode", "PHONE-8000-500");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("couponCode", "PHONE-8000-500");
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("quantity", 1);
        line.put("skuCode", "MJT74CH/A");
        second.put("items", List.of(line));
        assertThat(AgentConfirmPreviews.key("create_order", first))
                .isEqualTo(AgentConfirmPreviews.key("create_order", second));
    }

    private static Msg call(String id, String name, Map<String, Object> input) {
        return Msg.builder().role(MsgRole.ASSISTANT).content(List.<ContentBlock>of(
                ToolUseBlock.builder().id(id).name(name).input(input).build())).build();
    }

    private static Msg denied(String id, String name, String text) {
        return Msg.builder().role(MsgRole.TOOL).content(List.<ContentBlock>of(
                new ToolResultBlock(id, name, List.of(TextBlock.builder().text(text).build()), Map.of(),
                        ToolResultState.DENIED))).build();
    }

    private static String text(Msg msg) {
        ToolResultBlock block = (ToolResultBlock) msg.getContent().get(0);
        return ((TextBlock) block.getOutput().get(0)).getText();
    }
}
