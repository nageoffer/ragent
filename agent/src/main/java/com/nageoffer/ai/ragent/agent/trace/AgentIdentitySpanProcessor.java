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

package com.nageoffer.ai.ragent.agent.trace;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.jspecify.annotations.NonNull;

import java.util.List;

/**
 * span 启动时从父节点抄身份：身份只写在根上，Langfuse 不会把父节点的这几项回填给子节点，
 * 不抄的话按会话过滤、从消息记录反查都会漏掉子节点
 */
final class AgentIdentitySpanProcessor implements SpanProcessor {

    private static final List<AttributeKey<String>> INHERITED = List.of(
            AgentTraceAttributes.USER_ID,
            AgentTraceAttributes.SESSION_ID,
            RagentAttributes.TASK_ID,
            RagentAttributes.REPLY_TO_MESSAGE_ID,
            RagentAttributes.CONFIRM_MESSAGE_ID);

    @Override
    public void onStart(@NonNull Context parentContext, @NonNull ReadWriteSpan span) {
        if (!(Span.fromContext(parentContext) instanceof ReadableSpan parent)) {
            return;
        }
        for (AttributeKey<String> key : INHERITED) {
            String value = parent.getAttribute(key);
            if (value != null && span.getAttribute(key) == null) {
                span.setAttribute(key, value);
            }
        }
    }

    @Override
    public boolean isStartRequired() {
        return true;
    }

    @Override
    public void onEnd(@NonNull ReadableSpan span) {
    }

    @Override
    public boolean isEndRequired() {
        return false;
    }
}
