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
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderDO;
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderItemDO;
import com.nageoffer.ai.ragent.mcp.dao.mapper.AfterSaleMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.OrderItemMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.OrderMapper;
import com.nageoffer.ai.ragent.mcp.dao.result.AfterSaleDetailResult;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 订单详情、列表覆盖范围与售后窗口
 */
class BitOrderQueryMcpExecutorTest {

    private final OrderMapper orders = mock(OrderMapper.class);

    @BeforeAll
    static void initOrderItemColumns() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), OrderItemDO.class);
    }

    private String query(String userId, Map<String, Object> args) {
        BitOrderQueryMcpExecutor executor = new BitOrderQueryMcpExecutor(
                orders, mock(OrderItemMapper.class), mock(AfterSaleMapper.class));
        CallToolResult result = executor.queryOrderToolSpecification().callHandler().apply(null,
                new CallToolRequest("query_order", args, Map.of(McpToolResults.META_USER_ID, userId)));
        assertFalse(result.isError());
        return ((TextContent) result.content().get(0)).text();
    }

    @Test
    void onlyOwnerDetailShowsFullReceiver() {
        OrderDO order = OrderDO.builder().orderNo("88235").status("已支付待发货")
                .receiverName("张明").receiverPhone("13800138000")
                .receiverAddress("上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室").build();
        when(orders.selectByNo("88235", "A")).thenReturn(order);
        when(orders.countSince(eq("A"), any())).thenReturn(1L);
        when(orders.selectRecent(eq("A"), any(), eq(20))).thenReturn(List.of(order));

        Map<String, Object> args = Map.of("orderNo", "88235");
        assertTrue(query("A", args).contains("收货信息: 张明 | 13800138000 | 上海市浦东新区张江镇科苑路 88 号 3 号楼 501 室"));
        assertEquals("未找到订单 88235", query("B", args));
        String list = query("A", Map.of());
        assertTrue(list.contains("订单 88235"));
        assertFalse(list.contains("收货信息"));
        assertFalse(list.contains("张明") || list.contains("13800138000") || list.contains("科苑路"));
    }

    @Test
    void receiverFieldsKeepInternalSpacesAndUseDashForMissingValues() {
        OrderDO order = OrderDO.builder().orderNo("88236").status("已取消")
                .receiverName("  ").receiverAddress(" 上海市浦东新区 ").build();
        when(orders.selectByNo("88236", "A")).thenReturn(order);
        Map<String, Object> args = Map.of("orderNo", "88236");
        assertTrue(query("A", args).lines().anyMatch("收货信息: - | - | 上海市浦东新区"::equals));

        order.setReceiverName(" 王 小明 ");
        order.setReceiverPhone(" 13800138000 ");
        order.setReceiverAddress("   ");
        assertTrue(query("A", args).lines().anyMatch("收货信息: 王 小明 | 13800138000 | -"::equals));
    }

    @Test
    void headerSaysAllListedWhenTotalFits() {
        assertEquals("【近 3 个月共 8 笔订单，已全部列出】", BitOrderQueryMcpExecutor.listHeader(3, 8, 8));
    }

    @Test
    void headerCountsUnlistedOrders() {
        assertEquals("【近 3 个月共 1342 笔订单，以下为最近 20 笔，其余 1322 笔未列出】",
                BitOrderQueryMcpExecutor.listHeader(3, 1342, 20));
    }

    @Test
    void emptyWindowSuggestsWideningUntilMax() {
        assertEquals("近 3 个月没有订单；更早的购买可把 months 调大（最多 24）再查",
                BitOrderQueryMcpExecutor.listHeader(3, 0, 0));
        assertEquals("近 24 个月没有订单", BitOrderQueryMcpExecutor.listHeader(24, 0, 0));
    }

    /**
     * 售后窗口按原订单签收时间算；同一商品行有已完成的换货单时，换回来的新品期限另按知识库，回执要点明
     */
    @Test
    void exchangedLineWarnsWindowIsForOriginalOrder() {
        assertEquals("该商品行已有已完成的换货单 AS1（MG6W4CH/A），上面的窗口按原订单签收时间计算；"
                        + "换回新品的 7 天、15 天退换期限需人工核实，同单其他商品不受影响",
                BitOrderQueryMcpExecutor.exchangeNotice(List.of(
                        sale("AS1", "MG6W4CH/A", "换货", "已完成"),
                        sale("AS2", "MX2D3CH/A", "换货", "处理中"),
                        sale("AS3", "MH304CH/A", "退货退款", "已完成"))));
        assertNull(BitOrderQueryMcpExecutor.exchangeNotice(List.of(sale("AS2", "MX2D3CH/A", "换货", "处理中"))));
    }

    private static AfterSaleDetailResult sale(String no, String skuCode, String type, String status) {
        AfterSaleDetailResult row = new AfterSaleDetailResult();
        row.setAfterSaleNo(no);
        row.setSkuCode(skuCode);
        row.setType(type);
        row.setStatus(status);
        return row;
    }

    /**
     * 窗口从 N 个月前那天的北京时间 0 点算起，当天下的单也在窗口内
     */
    @Test
    void windowStartsAtBeijingMidnight() {
        Timestamp expected = Timestamp.from(Instant.parse("2026-08-13T16:00:00Z"));
        assertEquals(expected, BitOrderQueryMcpExecutor.windowStart(3, LocalDate.parse("2026-11-14")));
    }
}
