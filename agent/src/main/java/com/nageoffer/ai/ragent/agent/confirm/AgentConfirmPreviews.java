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

import cn.hutool.json.JSONUtil;
import com.nageoffer.ai.ragent.agent.dto.AgentConfirmField;
import io.agentscope.core.agent.RuntimeContext;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一次 run 内确认卡的预览结果：权限检查时按「工具名＋入参」写入，弹卡时由 Bridge 读出补进卡片字段
 * <p>
 * 预览没取到的调用另记一笔，拒绝文案改写时据此认出「确认前没取到信息」，与其他规则拒绝区分开
 */
public final class AgentConfirmPreviews {

    public static final String RUNTIME_CONTEXT_KEY = "ragent_confirm_previews";

    private final Map<String, List<AgentConfirmField>> fields = new ConcurrentHashMap<>();
    private final Set<String> failed = ConcurrentHashMap.newKeySet();

    public static AgentConfirmPreviews from(RuntimeContext ctx) {
        return ctx != null && ctx.get(RUNTIME_CONTEXT_KEY) instanceof AgentConfirmPreviews previews ? previews : null;
    }

    public void record(String toolName, Map<String, Object> input, List<AgentConfirmField> preview) {
        String key = key(toolName, input);
        failed.remove(key);
        fields.put(key, List.copyOf(preview));
    }

    public void markFailed(String toolName, Map<String, Object> input) {
        String key = key(toolName, input);
        fields.remove(key);
        failed.add(key);
    }

    /**
     * 没有预览的返回空列表，卡片只显示原始参数
     */
    public List<AgentConfirmField> fieldsOf(String toolName, Map<String, Object> input) {
        return fields.getOrDefault(key(toolName, input), List.of());
    }

    public boolean failed(String toolName, Map<String, Object> input) {
        return failed.contains(key(toolName, input));
    }

    /**
     * 入参按键排序后序列化，同一调用在权限检查与确认事件里取到的 Map 顺序不同也能对上
     */
    static String key(String toolName, Map<String, Object> input) {
        return toolName + "\n" + JSONUtil.toJsonStr(canonical(input == null ? Map.of() : input));
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), canonical(v)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(AgentConfirmPreviews::canonical).toList();
        }
        return value;
    }
}
