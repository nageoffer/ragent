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

package com.nageoffer.ai.ragent.agent.model;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.compat.minimax.MiniMaxFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;

/**
 * 保留 MiniMax 新模型支持的思考强度
 */
public class MiniMaxReasoningFormatter extends MiniMaxFormatter {

    @Override
    public void applyOptions(OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        super.applyOptions(request, options, defaultOptions);
        // AgentScope 2.0.2 会清掉 reasoning_effort，M4 和 M3.1-Flash 已支持
        request.setReasoningEffort(getOptionOrDefault(options, defaultOptions, GenerateOptions::getReasoningEffort));
    }
}
