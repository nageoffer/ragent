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

package com.nageoffer.ai.ragent.rag.rewrite;

import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.rewrite.MultiQuestionRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryTermMappingService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 关闭改写（rag.query-rewrite.enabled=false）时按标点拆题，不调模型
 */
class MultiQuestionRewriteDisabledTest {

    private final LLMService llmService = mock(LLMService.class);
    private final QueryTermMappingService queryTermMappingService = mock(QueryTermMappingService.class);

    @Test
    void splitsByPunctuationAndAppendsQuestionMark() {
        RAGConfigProperties properties = new RAGConfigProperties();
        properties.setQueryRewriteEnabled(false);
        when(queryTermMappingService.normalize(anyString())).thenAnswer(inv -> inv.getArgument(0));
        MultiQuestionRewriteService service = new MultiQuestionRewriteService(
                llmService, properties, queryTermMappingService, mock(PromptTemplateLoader.class));

        RewriteResult result = service.rewriteWithSplit("年假有几天？病假怎么请。", List.of());

        assertThat(result.rewrittenQuestion()).isEqualTo("年假有几天？病假怎么请。");
        assertThat(result.subQuestions()).containsExactly("年假有几天？", "病假怎么请？");
        verifyNoInteractions(llmService);
    }
}
