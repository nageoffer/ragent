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

import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalBudget;
import lombok.Builder;
import lombok.Data;

/**
 * 检索上下文
 * 携带检索所需的所有信息，在多个通道之间传递
 */
@Data
@Builder
public class SearchContext {

    /**
     * 检索问题：当前子问题
     */
    private String question;

    /**
     * 检索预算：召回扇出 / Rerank 候选池上限 / 最终条数，三段各自独立
     * 各阶段只读属于自己的那一段，避免用一个 topK 承载多重语义
     */
    private RetrievalBudget budget;

    /**
     * 检索作用域：定向命中库还是全库，请求入口算一次，各通道共读一份
     */
    private RetrievalScope retrievalScope;
}
