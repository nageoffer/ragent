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

package com.nageoffer.ai.ragent.core.parser;

import com.nageoffer.ai.ragent.core.chunk.ChunkingService;
import com.nageoffer.ai.ragent.core.chunk.blockaware.BlockAwareChunkerDispatcher;
import com.nageoffer.ai.ragent.core.chunk.blockaware.ChunkPacker;
import com.nageoffer.ai.ragent.core.chunk.blockaware.HeadingChunker;
import com.nageoffer.ai.ragent.core.chunk.blockaware.HeadingHandler;
import com.nageoffer.ai.ragent.core.chunk.blockaware.ListChunker;
import com.nageoffer.ai.ragent.core.chunk.model.Chunk;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkBudget;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import com.nageoffer.ai.ragent.core.parser.model.ListBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 嵌套列表从解析、渲染到分块都保留层级：子项各占一行、缩进在父项之下，顶层项数与编号不变
 */
class MarkdownDocumentParserTest {

    /**
     * 耳机排查手册「只有一只有声音」的步骤原文，子项句末不带标点
     */
    private static final String AIRPODS_STEPS = """
            1. **两只都放回充电盒，合盖等 15 秒再打开**——连接状态临时异常时，这一步就能恢复
            2. **清理无声那只的出声口**——耳垢堵塞会让声音变得极小，听起来像没声音。用干燥软毛刷横向清理，不要往里捅
            3. **检查音频平衡，调回居中**——「设置－辅助功能－音频与视觉」里，左右平衡滑块如果偏向一侧，会造成一只声音很小的错觉，把它拖回正中间。这一项被误改的情况不少
            4. **重置并重新配对**——按型号操作：
               - AirPods Pro 3 与 AirPods 5：两只放回充电盒，合盖等 30 秒；在 iPhone「设置－蓝牙」里点这副 AirPods 的信息按钮，选「忽略此设备」；打开盒盖，指示灯亮起后连按两下充电盒正面，灯闪白光时再连按两下，闪得更快时第三次连按两下；指示灯先闪琥珀色再闪白色，就按 iPhone 屏幕提示重新配对
               - AirPods Max 2：同时按住噪声控制按钮和数码表冠约 15 秒，指示灯先闪琥珀色再闪白色后重新配对
               - 指示灯一直不闪白光：AirPods Pro 3 与 AirPods 5 放回盒中合盖等 20 秒，再从打开盒盖那一步重做；AirPods Max 2 先充电几分钟，再重新同时按住两个按钮
            5. **按这些步骤处理后仍只有一只有声音的，可送修检测**
            """;

    /**
     * 手机用户手册「充电与电量管理」的步骤原文，子项句末已有句号
     */
    private static final String PHONE_CHARGING_STEPS = """
            1. 用 USB-C 线连接电源适配器或电脑充电。标称的快充速度需要足够功率的适配器，各机型要求不同：iPhone 16、iPhone 17e、iPhone Air 的「30 分钟充至 50%」需 20 瓦或以上；iPhone 17 的「20 分钟充至 50%」需 40 瓦或以上；iPhone 18 Pro 与 Pro Max 的「约 15 分钟充至 50%」需支持可调电压供电（AVS）的 60 瓦或以上；iPhone Duo 的「约 20 分钟充至 50%」需 60 瓦或以上。电脑 USB 口功率低，充电会明显变慢。
            2. 在售机型都支持 MagSafe 与 Qi2 无线充电，手机背面要与充电器中心对齐，保护壳过厚或夹着卡片时先取下。
            3. **充到 80% 左右就不再涨，通常不是故障**，是下面两种设置之一，都在「设置－电池－充电」里：
               - **充电上限**：可在 80% 到 100% 之间按 5% 选。设在 100% 以下时，充到上限附近就停，插着电电量掉超过 5% 才会续充，偶尔充满一次用来校准电量显示。
               - **优化电池充电**：上限为 100% 时才生效。系统学习你的充电习惯，预测会长时间插着电时先暂缓在 80%，在你通常拔线前充满；急着用时在锁定屏幕上按住那条通知，点「立即充电」。
            4. 机身过热时系统会暂停充电并提示，停止使用、取下保护壳，降温后会自动恢复。
            """;

    private static final String AIRPODS_HEADING = "一、只有一只有声音";

    @Test
    @DisplayName("无标点的子列表：子项各占一行挂在父项下，第二个顶层项仍是第 2 步")
    void nestedBranchesStayUnderParentWithoutPunctuation() {
        String markdown = """
                1. 主步骤
                   - 甲路径
                   - 乙路径
                2. 结束
                """;
        List<Block> blocks = parse(markdown);

        assertEquals(List.of("主步骤\n   - 甲路径\n   - 乙路径", "结束"), onlyList(blocks).items());
        assertEquals(markdown.strip(), BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("耳机手册原文不改：第 4 步的三个分支各自成行，型号不再接到上一分支句尾")
    void airpodsResetBranchesKeepTheirOwnLines() {
        List<Block> blocks = parse(AIRPODS_STEPS);
        List<String> items = onlyList(blocks).items();

        assertEquals(5, items.size());
        List<String> step4 = items.get(3).lines().toList();
        assertEquals(4, step4.size());
        assertEquals("重置并重新配对——按型号操作：", step4.get(0));
        assertTrue(step4.get(1).startsWith("   - AirPods Pro 3 与 AirPods 5："));
        assertTrue(step4.get(2).startsWith("   - AirPods Max 2："));
        assertTrue(step4.get(3).startsWith("   - 指示灯一直不闪白光："));
        // 加粗标记按现有约定丢弃，其余与原文逐字一致
        assertEquals(AIRPODS_STEPS.replace("**", "").strip(), BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("已有句号的手机手册：两条充电设置分别成行，各只出现一次")
    void phoneChargingSettingsKeepTheirOwnLines() {
        List<Block> blocks = parse(PHONE_CHARGING_STEPS);
        List<String> items = onlyList(blocks).items();

        assertEquals(4, items.size());
        List<String> step3 = items.get(2).lines().toList();
        assertEquals(3, step3.size());
        assertTrue(step3.get(1).startsWith("   - 充电上限："));
        assertTrue(step3.get(2).startsWith("   - 优化电池充电："));
        assertEquals(PHONE_CHARGING_STEPS.replace("**", "").strip(), BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("多级嵌套与父项后续正文：层级、编号与先后顺序不变，子步骤不顶占顶层编号")
    void multiLevelNestingKeepsOrderAndTopLevelNumbering() {
        List<Block> blocks = parse("""
                1. 准备
                   1. 关机
                   2. 取下保护壳
                      - 硅胶壳直接取
                      - 磁吸壳先滑开

                   以上做完再继续
                2. 清洁
                """);

        assertEquals(List.of(
                "准备\n   1. 关机\n   2. 取下保护壳\n      - 硅胶壳直接取\n      - 磁吸壳先滑开\n   以上做完再继续",
                "清洁"
        ), onlyList(blocks).items());
        assertEquals("""
                1. 准备
                   1. 关机
                   2. 取下保护壳
                      - 硅胶壳直接取
                      - 磁吸壳先滑开
                   以上做完再继续
                2. 清洁""", BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("子项缩进跟随父项标记宽度，有序子列表沿用原文起始编号")
    void nestedIndentFollowsParentMarkerWidth() {
        List<Block> bullet = parse("""
                - 父项

                  3. 子三
                  4. 子四
                - 尾项
                """);
        assertEquals(List.of("父项\n  3. 子三\n  4. 子四", "尾项"), onlyList(bullet).items());

        List<Block> tenSteps = parse("""
                1. 一
                2. 二
                3. 三
                4. 四
                5. 五
                6. 六
                7. 七
                8. 八
                9. 九
                10. 十
                    - 子项
                """);
        assertEquals("十\n    - 子项", onlyList(tenSteps).items().get(9));
        assertTrue(BlockTextRenderer.render(tenSteps).endsWith("9. 九\n10. 十\n    - 子项"));
    }

    @Test
    @DisplayName("子项内手工折行：续行缩进到子项自己的正文列，不落回父项那一列")
    void nestedItemContinuationAlignsToItsOwnContentColumn() {
        List<Block> blocks = parse("""
                1. 按机型处理
                   - 甲型送修
                   - 乙型换机
                     保留凭证
                2. 结束
                """);

        assertEquals(List.of("按机型处理\n   - 甲型送修\n   - 乙型换机\n     保留凭证", "结束"),
                onlyList(blocks).items());
        assertEquals("""
                1. 按机型处理
                   - 甲型送修
                   - 乙型换机
                     保留凭证
                2. 结束""", BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("父项没有正文只有子列表：子项仍留在父项下，不提升成顶层步骤")
    void nestedListUnderBodylessParentStaysNested() {
        List<Block> blocks = parse("""
                1.
                   1. 申请
                   2. 审核
                2. 到账
                """);

        assertEquals(List.of("\n   1. 申请\n   2. 审核", "到账"), onlyList(blocks).items());
        // 父项没有正文，渲染出的标记行只剩标记自带的空格，子项从下一行起
        assertEquals("1. " + "\n   1. 申请\n   2. 审核\n2. 到账", BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("父项下相邻的两组子列表：空行保住分组边界，不同分组不压成同一段")
    void adjacentSiblingListsKeepTheirOwnGroup() {
        String twoGroups = """
                1. 以下两组材料任选一组
                   - 电子发票
                   - 订单编号

                   * 付款记录
                   * 设备序列号
                   * 收货凭证
                2. 提交申请
                """;
        String otherSplit = """
                1. 以下两组材料任选一组
                   - 电子发票
                   - 订单编号
                   - 付款记录

                   * 设备序列号
                   * 收货凭证
                2. 提交申请
                """;

        List<String> items = onlyList(parse(twoGroups)).items();
        assertEquals(List.of(
                "以下两组材料任选一组\n   - 电子发票\n   - 订单编号\n\n   - 付款记录\n   - 设备序列号\n   - 收货凭证",
                "提交申请"), items);
        assertNotEquals(items, onlyList(parse(otherSplit)).items());

        // 两组之间用分隔线隔开也是分组，分隔线本身不产生文本，不能因此把两组接成一串
        String dividerSplit = """
                1. 以下两组材料任选一组
                   - 电子发票
                   - 订单编号

                   ---

                   - 付款记录
                   - 设备序列号
                   - 收货凭证
                2. 提交申请
                """;
        List<String> divided = onlyList(parse(dividerSplit)).items();
        assertEquals(items, divided);
        assertNotEquals(divided, onlyList(parse(otherSplit)).items());
    }

    @Test
    @DisplayName("没有嵌套的普通列表输出不变：加粗、链接、行内代码与段内换行照旧")
    void plainListsKeepPreviousOutput() {
        List<Block> blocks = parse("""
                - **加粗**开头，带[链接](https://example.com)和`代码`
                - 第一行
                  第二行

                1. 甲
                2. 乙
                """);

        assertEquals(2, blocks.size());
        assertEquals(List.of("加粗开头，带[链接](https://example.com)和`代码`", "第一行\n第二行"),
                assertInstanceOf(ListBlock.class, blocks.get(0)).items());
        assertEquals(List.of("甲", "乙"), assertInstanceOf(ListBlock.class, blocks.get(1)).items());
        assertEquals("- 加粗开头，带[链接](https://example.com)和`代码`\n- 第一行\n第二行\n\n1. 甲\n2. 乙",
                BlockTextRenderer.render(blocks));
    }

    @Test
    @DisplayName("真实分块：默认预算整节一块；小预算只在顶层项之间切开，后续块编号接着排")
    void chunksKeepBranchesWithTheirParentStep() {
        List<Block> blocks = parse("## " + AIRPODS_HEADING + "\n\n" + AIRPODS_STEPS);
        String rendered = AIRPODS_STEPS.replace("**", "").strip();

        List<Chunk> whole = chunk(blocks, ChunkBudget.defaults());
        assertEquals(1, whole.size());
        assertEquals("## " + AIRPODS_HEADING + "\n\n" + rendered, whole.get(0).content());
        assertEquals(AIRPODS_HEADING + "\n\n" + rendered, whole.get(0).embeddingText());

        // 容忍倍数取 1，整份清单超出后按 240 字分组：第 4 步自身超预算，带着三个分支独占一块
        List<String> items = onlyList(blocks).items();
        List<Chunk> tight = chunk(blocks, new ChunkBudget(240, 24, 5, 1));
        assertEquals(List.of(
                "## " + AIRPODS_HEADING + "\n\n1. " + items.get(0) + "\n2. " + items.get(1) + "\n3. " + items.get(2),
                "4. " + items.get(3),
                "5. " + items.get(4)
        ), tight.stream().map(Chunk::content).toList());
        assertEquals(AIRPODS_HEADING + "\n4. " + items.get(3), tight.get(1).embeddingText());
    }

    private static List<Block> parse(String markdown) {
        return new MarkdownDocumentParser()
                .parseStructured(markdown.getBytes(StandardCharsets.UTF_8), "text/markdown", Map.of())
                .blocks();
    }

    private static ListBlock onlyList(List<Block> blocks) {
        List<ListBlock> lists = blocks.stream()
                .filter(ListBlock.class::isInstance)
                .map(ListBlock.class::cast)
                .toList();
        assertEquals(1, lists.size());
        return lists.get(0);
    }

    /**
     * 样本只含标题和列表，只装这两种 chunker
     */
    private static List<Chunk> chunk(List<Block> blocks, ChunkBudget budget) {
        ChunkingService service = new ChunkingService(new BlockAwareChunkerDispatcher(
                new HeadingHandler(), new ChunkPacker(), List.of(new HeadingChunker(), new ListChunker())));
        return service.chunk(blocks, budget);
    }
}
