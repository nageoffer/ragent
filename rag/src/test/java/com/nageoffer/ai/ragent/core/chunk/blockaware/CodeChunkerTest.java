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

package com.nageoffer.ai.ragent.core.chunk.blockaware;

import com.nageoffer.ai.ragent.core.chunk.model.ChunkBudget;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkDraft;
import com.nageoffer.ai.ragent.core.parser.model.CodeBlock;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.parser.Parser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class CodeChunkerTest {

    @ParameterizedTest
    @ValueSource(strings = {"example", "before\n```\nafter", "before\n````\nafter"})
    void renderedChunkPreservesCodeBody(String code) {
        CodeBlock block = new CodeBlock(null, "markdown", code);
        ChunkContext context = ChunkContext.of(List.of(), ChunkBudget.defaults());
        ChunkDraft draft = new CodeChunker().chunk(block, context).get(0);

        FencedCodeBlock rendered = assertInstanceOf(FencedCodeBlock.class,
                Parser.builder().build().parse(draft.content()).getFirstChild());
        assertEquals(code + "\n", rendered.getLiteral());
        assertEquals("markdown", rendered.getInfo());
        assertNull(rendered.getNext());
        assertEquals(code, draft.embeddingBody());
    }
}
