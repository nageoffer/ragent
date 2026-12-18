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

import com.nageoffer.ai.ragent.rag.core.rewrite.QueryTermMappingUtil;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueryTermMappingUtilTest {

    @Test
    void shouldReplaceWhenTargetIsPrefixOfSource() {
        assertThat(QueryTermMappingUtil.applyMapping("AB", "AB", "A"))
                .isEqualTo("A");
    }

    @Test
    void shouldReplaceCitySuffixMapping() {
        assertThat(QueryTermMappingUtil.applyMapping("北京市的流程", "北京市", "北京"))
                .isEqualTo("北京的流程");
    }

    @Test
    void shouldNotDoubleReplaceWhenTextAlreadyContainsTarget() {
        assertThat(QueryTermMappingUtil.applyMapping("平安保险的报案流程", "平安", "平安保险"))
                .isEqualTo("平安保险的报案流程");
    }

    @Test
    void shouldReplaceExpansionWhenTextIsOnlySource() {
        assertThat(QueryTermMappingUtil.applyMapping("平安的报案流程", "平安", "平安保险"))
                .isEqualTo("平安保险的报案流程");
    }

    @Test
    void shouldReplaceShorterTargetWhenItIsNotSourcePrefix() {
        assertThat(QueryTermMappingUtil.applyMapping("中国平安的流程", "中国平安", "平安"))
                .isEqualTo("平安的流程");
    }

    @Test
    void shouldKeepTextWhenSourceAndTargetAreSame() {
        assertThat(QueryTermMappingUtil.applyMapping("AB", "AB", "AB"))
                .isEqualTo("AB");
    }

    @Test
    void shouldKeepTextWhenNoSourceMatched() {
        assertThat(QueryTermMappingUtil.applyMapping("年假怎么计算", "报销", "报销流程"))
                .isEqualTo("年假怎么计算");
    }

    @Test
    void shouldReturnOriginalWhenTextIsBlank() {
        assertThat(QueryTermMappingUtil.applyMapping("", "AB", "A")).isEmpty();
        assertThat(QueryTermMappingUtil.applyMapping(null, "AB", "A")).isNull();
    }
}
