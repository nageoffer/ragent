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

package com.nageoffer.ai.ragent.rag.core.intent;

import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IntentResolverTest {

    private final IntentClassifier classifier = mock(IntentClassifier.class);
    private final IntentResolver resolver = new IntentResolver(classifier, Runnable::run);

    @Test
    void eachSubQuestionKeepsItsOwnQualifiedIntents() {
        when(classifier.classifyTargets("AirPods Pro 左耳没声音怎么办")).thenReturn(List.of(
                score("airpods-troubleshoot", 0.9), score("airpods-warranty", 0.7)));
        when(classifier.classifyTargets("能退货吗")).thenReturn(List.of(
                score("return-policy", 0.85), score("exchange-policy", 0.6)));

        List<SubQuestionIntent> subIntents = resolver.resolve(new RewriteResult(
                "AirPods Pro 左耳没声音怎么办，能退货吗",
                List.of("AirPods Pro 左耳没声音怎么办", "能退货吗")));

        assertThat(subIntents).extracting(si -> si.nodeScores().stream().map(ns -> ns.getNode().getId()).toList())
                .containsExactly(
                        List.of("airpods-troubleshoot", "airpods-warranty"),
                        List.of("return-policy", "exchange-policy"));
    }

    private static NodeScore score(String id, double score) {
        return new NodeScore(IntentNode.builder().id(id).name(id).build(), score);
    }
}
