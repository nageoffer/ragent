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

package com.nageoffer.ai.ragent.mcp.executor.bit;

import com.nageoffer.ai.ragent.mcp.dao.entity.OrderDO;
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderItemDO;
import com.nageoffer.ai.ragent.mcp.dao.result.CartLineResult;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults.PreviewField;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 确认卡预览：标记识别、下单与支付的预览字段
 */
class BitConfirmPreviewTest {

    @Test
    void previewFlagOnlyFromCallMeta() {
        assertTrue(McpToolResults.preview(new CallToolRequest("create_order", Map.of(),
                Map.of(McpToolResults.META_CONFIRM_PREVIEW, true))));
        assertFalse(McpToolResults.preview(new CallToolRequest("create_order", Map.of(), Map.of())));
        assertFalse(McpToolResults.preview(new CallToolRequest("create_order",
                Map.of(McpToolResults.META_CONFIRM_PREVIEW, true), null)));
    }

    @Test
    void previewFieldsSerializeInOrder() {
        String text = ((TextContent) McpToolResults.previewFields(List.of(
                new PreviewField("商品合计", "9999.00"), new PreviewField("预计实付", "9499.00"))).content().get(0)).text();
        assertEquals("{\"fields\":[{\"label\":\"商品合计\",\"value\":\"9999.00\"},"
                + "{\"label\":\"预计实付\",\"value\":\"9499.00\"}]}", text);
    }

    /**
     * ORD-15 的真实数据：一台 iPhone 18 Pro，手机券减 500，收货信息沿用最近一笔订单，地址写全、手机号打码
     */
    @Test
    void createPreviewListsItemsAmountsAndFullAddress() {
        BitOrderCreateMcpExecutor.Quote quote = new BitOrderCreateMcpExecutor.Quote(null,
                List.of(line("MJT74CH/A", "iPhone 18 Pro 256GB 黑色", "9999.00", 1)),
                new BigDecimal("9999.00"), new BigDecimal("500.00"), "手机专享券（PHONE-8000-500），抵扣 500.00",
                new BitOrderCreateMcpExecutor.Receiver("张明", "13800138000", "上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室"));
        assertEquals(List.of(
                new PreviewField("商品", "iPhone 18 Pro 256GB 黑色（MJT74CH/A）×1，单价 9999.00"),
                new PreviewField("商品合计", "9999.00"),
                new PreviewField("优惠券", "手机专享券（PHONE-8000-500），抵扣 500.00"),
                new PreviewField("预计实付", "9499.00"),
                new PreviewField("收货信息", "张明 / 138****8000 / 上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室")),
                BitOrderCreateMcpExecutor.previewFields(quote));
    }

    @Test
    void createPreviewNumbersLinesAndOmitsCouponWhenNone() {
        BitOrderCreateMcpExecutor.Quote quote = new BitOrderCreateMcpExecutor.Quote(null,
                List.of(line("A", "表带", "379.00", 2), line("B", "保护壳", "399.00", 1)),
                new BigDecimal("1157.00"), BigDecimal.ZERO, null,
                new BitOrderCreateMcpExecutor.Receiver("张明", "13800138000", "上海市浦东新区某路 1 号"));
        List<PreviewField> fields = BitOrderCreateMcpExecutor.previewFields(quote);
        assertEquals("商品 1", fields.get(0).label());
        assertEquals("商品 2", fields.get(1).label());
        assertEquals(new PreviewField("预计实付", "1157.00"), fields.get(3));
        assertTrue(fields.stream().noneMatch(field -> field.label().equals("优惠券")));
    }

    @Test
    void createPreviewShowsSameReasonAsOrder() {
        assertEquals(List.of(new PreviewField("预计无法下单", "AirPods Pro 3（MFHP4CH/A）已经缺货，本单未创建")),
                BitOrderCreateMcpExecutor.previewFields(
                        BitOrderCreateMcpExecutor.Quote.rejected("AirPods Pro 3（MFHP4CH/A）已经缺货，本单未创建")));
    }

    @Test
    void payPreviewShowsStatusItemsAmountAndAddress() {
        OrderDO order = OrderDO.builder().orderNo("2129155694643208194").status(BitOrderReleaser.STATUS_PENDING)
                .payAmount(new BigDecimal("9499.00")).receiverName("张明").receiverPhone("13800138000")
                .receiverAddress("上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室").build();
        OrderItemDO item = OrderItemDO.builder().orderNo("2129155694643208194").skuCode("MJT74CH/A")
                .skuName("iPhone 18 Pro 256GB 黑色").price(new BigDecimal("9999.00")).quantity(1).build();
        assertEquals(List.of(
                new PreviewField("订单状态", "待支付"),
                new PreviewField("商品", "iPhone 18 Pro 256GB 黑色（MJT74CH/A）×1，单价 9999.00"),
                new PreviewField("应付金额", "9499.00"),
                new PreviewField("收货信息", "张明 / 138****8000 / 上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室")),
                BitOrderPayMcpExecutor.previewFields(order, List.of(item)));
    }

    private static CartLineResult line(String skuCode, String name, String price, int quantity) {
        CartLineResult line = new CartLineResult();
        line.setSkuCode(skuCode);
        line.setSkuName(name);
        line.setPrice(new BigDecimal(price));
        line.setQuantity(quantity);
        return line;
    }
}
