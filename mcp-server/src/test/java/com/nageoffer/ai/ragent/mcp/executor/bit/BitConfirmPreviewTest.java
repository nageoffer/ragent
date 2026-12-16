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

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nageoffer.ai.ragent.mcp.config.bit.BitProperties;
import com.nageoffer.ai.ragent.mcp.dao.entity.CartDO;
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderDO;
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderItemDO;
import com.nageoffer.ai.ragent.mcp.dao.mapper.CartMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.OrderItemMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.OrderMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.ProductSkuMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.UserCouponMapper;
import com.nageoffer.ai.ragent.mcp.dao.result.CartLineResult;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults.PreviewField;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
     * ORD-15：一台 iPhone 18 Pro，手机券减 500，收货信息沿用最近一笔订单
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
                new PreviewField("收货信息", "张明 / 13800138000 / 上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室")),
                BitOrderCreateMcpExecutor.previewFields(quote));
    }

    @Test
    void createPreviewNumbersLinesAndSaysCouponUnusedWhenNone() {
        BitOrderCreateMcpExecutor.Quote quote = new BitOrderCreateMcpExecutor.Quote(null,
                List.of(line("A", "表带", "379.00", 2), line("B", "保护壳", "399.00", 1)),
                new BigDecimal("1157.00"), BigDecimal.ZERO, null,
                new BitOrderCreateMcpExecutor.Receiver("张明", "13800138000", "上海市浦东新区某路 1 号"));
        List<PreviewField> fields = BitOrderCreateMcpExecutor.previewFields(quote);
        assertEquals("商品 1", fields.get(0).label());
        assertEquals("商品 2", fields.get(1).label());
        assertEquals(new PreviewField("优惠券", "未使用"), fields.get(3));
        assertEquals(new PreviewField("预计实付", "1157.00"), fields.get(4));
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
                new PreviewField("收货信息", "张明 / 13800138000 / 上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室")),
                BitOrderPayMcpExecutor.previewFields(order, List.of(item)));
    }

    @Test
    void payPreviewUsesDashForMissingPhone() {
        OrderDO order = OrderDO.builder().status(BitOrderReleaser.STATUS_PENDING)
                .receiverName("张明").receiverAddress("上海市浦东新区科苑路 88 号").build();
        assertTrue(BitOrderPayMcpExecutor.previewFields(order, List.of())
                .contains(new PreviewField("收货信息", "张明 / - / 上海市浦东新区科苑路 88 号")));
    }

    @Test
    void previewAndReceiptShowTheReceiverWrittenToTheOrder() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), CartDO.class);
        String oldAddress = "上海市浦东新区科苑路 88 号";
        String newAddress = "上海市徐汇区宜山路 700 号 B 栋 1201 室";
        assertReceiver(Map.of(), "张明", "13800138000", oldAddress, true);
        assertReceiver(Map.of("receiverAddress", newAddress), "张明", "13800138000", newAddress, true);
        assertReceiver(Map.of("receiverName", "李雷", "receiverPhone", "13912345678", "receiverAddress", newAddress),
                "李雷", "13912345678", newAddress, false);
    }

    private static void assertReceiver(Map<String, Object> specified, String name, String phone, String address,
                                       boolean inherited) {
        CartMapper cart = mock(CartMapper.class);
        ProductSkuMapper stock = mock(ProductSkuMapper.class);
        OrderMapper orders = mock(OrderMapper.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        BitOrderCreateMcpExecutor executor = new BitOrderCreateMcpExecutor(cart, stock, orders,
                mock(OrderItemMapper.class), mock(UserCouponMapper.class), new TransactionTemplate(transactions),
                new BitProperties());
        CartLineResult item = line("MDF44FE/A", "表带", "379.00", 1);
        item.setCategory("配件");
        item.setStatus("在售");
        item.setStock(3);
        when(cart.selectLines("A")).thenReturn(List.of(item));
        when(cart.selectLinesForUpdate("A", List.of(item.getSkuCode()))).thenReturn(List.of(item));
        when(stock.deductStock(item.getSkuCode(), 1)).thenReturn(1);
        when(cart.deductQuantity("A", item.getSkuCode(), 1)).thenReturn(1);
        when(orders.selectLatestReceiver("A")).thenReturn(OrderDO.builder().receiverName("张明")
                .receiverPhone("13800138000").receiverAddress("上海市浦东新区科苑路 88 号").build());

        Map<String, Object> args = new HashMap<>(specified);
        args.put("items", List.of(Map.of("skuCode", item.getSkuCode(), "quantity", 1)));
        var handler = executor.createOrderToolSpecification().callHandler();
        CallToolResult preview = handler.apply(null, new CallToolRequest("create_order", args,
                Map.of(McpToolResults.META_USER_ID, "A", McpToolResults.META_CONFIRM_PREVIEW, true)));
        assertTrue(((TextContent) preview.content().get(0)).text().contains(name + " / " + phone + " / " + address));
        CallToolResult result = handler.apply(null, new CallToolRequest("create_order", args,
                Map.of(McpToolResults.META_USER_ID, "A")));
        String receipt = ((TextContent) result.content().get(0)).text();
        assertFalse(result.isError(), receipt);
        assertTrue(receipt.lines().anyMatch(("收货人: " + name)::equals));
        assertTrue(receipt.lines().anyMatch(("手机号: " + phone)::equals));
        assertTrue(receipt.lines().anyMatch(("收货地址: " + address)::equals));
        assertEquals(inherited, receipt.contains("未填写的收货信息沿用了最近一笔订单"));
        ArgumentCaptor<OrderDO> saved = ArgumentCaptor.forClass(OrderDO.class);
        verify(orders).insert(saved.capture());
        assertEquals(name, saved.getValue().getReceiverName());
        assertEquals(phone, saved.getValue().getReceiverPhone());
        assertEquals(address, saved.getValue().getReceiverAddress());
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
