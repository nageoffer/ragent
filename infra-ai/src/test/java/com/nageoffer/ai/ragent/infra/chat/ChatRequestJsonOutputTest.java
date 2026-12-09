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

package com.nageoffer.ai.ragent.infra.chat;

import com.google.gson.JsonObject;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import com.nageoffer.ai.ragent.infra.model.ModelTarget;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 线格式回归护栏：response_format 只在调用方要求 JSON 输出时发送，没要求的请求体保持原样
 */
class ChatRequestJsonOutputTest {

    private static final String FIELD = "response_format";

    /**
     * 输入审核所在 standard 档的两家候选都走这个字段
     */
    @Test
    void shouldAskForJsonObjectWhenRequested() {
        for (AbstractOpenAIStyleChatClient client : List.of(new BaiLianChatClient(), new DeepSeekChatClient())) {
            JsonObject body = client.buildRequestBody(request(Boolean.TRUE), target(), false);
            assertEquals("json_object", body.getAsJsonObject(FIELD).get("type").getAsString());
        }
    }

    @Test
    void shouldLeaveBodyUntouchedWhenNotRequested() {
        assertFalse(new BaiLianChatClient().buildRequestBody(request(null), target(), false).has(FIELD));
        assertFalse(new BaiLianChatClient().buildRequestBody(request(Boolean.FALSE), target(), false).has(FIELD));
        assertFalse(new DeepSeekChatClient().buildRequestBody(request(null), target(), true).has(FIELD));
    }

    private ChatRequest request(Boolean jsonOutput) {
        return ChatRequest.builder()
                .messages(List.of(ChatMessage.user("只输出 JSON")))
                .jsonOutput(jsonOutput)
                .build();
    }

    private ModelTarget target() {
        AIModelProperties.ModelCandidate candidate = new AIModelProperties.ModelCandidate();
        candidate.setModel("test-model");
        return new ModelTarget("test-id", candidate, new AIModelProperties.ProviderConfig(), null);
    }
}
