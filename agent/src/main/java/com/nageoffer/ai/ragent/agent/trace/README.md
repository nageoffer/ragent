# 追踪属性取舍

OTel 语义约定里同一份事实经常有两三种写法，全写上去只会在后端留下重复键。这里记的是看着像冗余、其实不能删的几处，以及换后端或配重试前要先处理的事。想删属性之前先在 Langfuse 上确认它确实没有读者。

## 不许跟着删的


`observe()` 里三行状态赋值是 `ragent.tool.batch.outcome` 的唯一来源：

```java
outcome.awaiting = true;                 // RequireUserConfirmEvent
outcome.denied = true;                   // AllToolsDeniedEvent
outcome.member(...)                       // 短路调用要跳过，混批里另有人被拒时会报错整批结局
```

这几个分支本身承重，批级结局靠的就是这三行。

`span.recordException` 也进不了索引，但它是异常栈唯一载体，一行而已，留着。

`AgentToolBodyTracer.trace()` 不是纯观测——里面的 `facts.markStarted / markEnded / markTerminated / markReturned` 有两个业务读者：`AgentStreamEventBridge` 拿去填 SSE 块和落库字段，`AgentToolBatchMiddleware` 拿 `startedAt()` 判断调用有没有真进过工具体。方法体不能绕过，调用顺序不能改。

## generation 契约（v3）

一次对话里每次真实的模型 HTTP 请求记一条 `langfuse.observation.type=generation`，下游按 `ragent.generation.purpose` 归类成本，不认 span 名。`ragent.contract.version` 从 3 起带这把键。

| purpose | 调用 | 节点建在哪 | 父节点 |
|---|---|---|---|
| `main` | 主推理 | 官方 `chat <model>`，Enrichment 的 `onModelCall` 补写 | `reasoning` |
| `final_answer` | 迭代上限后的收尾总结 | 同上，凭 `ModelCallInput.tools() == null` 认出，不写 `round_index` | 根 |
| `context_compaction` | 上下文压缩摘要 | `AgentSummaryTracer` | 根 |
| `memory_judge_flush` | flush_memory 里的 Judge | `AgentMemoryJudgeTracer` | `execute_tool flush_memory` |
| `memory_judge_background` | 轮次结束后的后台学习 Judge | `AgentMemoryJudgeTracer`，自成一条 trace，根上带契约版本（调度线程上带过来的上一轮根不认）；会话取这批发言最后一条所在的会话，跨会话时可能不是触发它的那个；不写任务 | 无 |
| `query_rewrite` / `intent_classify` / `ambiguity_check` | 检索改写、意图识别（llm 或 jev）、歧义确认 | infra-ai `ModelGenerationSpans`，用途由 `KnowledgeSearchFacade` 调 `KnowledgeSearchSpans.trace` 时声明、放进上下文 | 对应的 rag 阶段 span |
| `embedding` / `rerank` | 查询向量化、重排 | 同上，用途按服务类型固定 | `channel vector` / `rerank` |
| `input_guard` | 入口审核（llm 或 jev） | infra-ai `ModelGenerationSpans` 先记进 `AgentInputGuard` 放的 sink，Enrichment 补 `input_guard` 节点时补写 | `input_guard` |
| `unknown` | 调用方没声明用途 | infra-ai 兜底 | — |

infra-ai 的节点建在各客户端真正发 HTTP 的方法里，不建在 `ModelRoutingExecutor`：降级时每个候选的每次尝试各一条，失败的那条是 ERROR、没有用量；embedding 分批时每批一条；重排在候选为空时不发请求，也就没有节点。没有有效父 span 时一律原样执行，WorkFlow 问答与文档摄取走同一批客户端，不会多出孤立的 trace。入口审核例外：它跑在根 span 之前，`AgentInputGuard` 用 `withDeferred` 放一个 sink，调用照常执行，节点名、用途、起止时刻与用量先记进 sink，随放行记录交给 Enrichment，补 `input_guard` 节点时用 `replay` 补成它下面的 generation；被拦截与审核失败不进 trace，这几次调用也就不记。这一层与压缩摘要、记忆 Judge 一样只记模型与用量，不记正文。

`usage_details` 的键各家统一：`input`（已扣掉缓存命中与写入）、`input_cached_tokens`、`cache_creation_input_tokens`、`output` 四项互不重叠，`total` 是上游报的总计，不与分项相加。`cache_creation_input_tokens` 只在上游报了才写，缺这个键表示未知；`input_cached_tokens` 在 Agent 侧总会写（`ChatUsage` 是 int，分不出没报与 0），infra-ai 侧上游没报就不写。向量化报 `prompt_tokens`、重排只报 `total_tokens`，都写进 `input`，按 Token 计费。缓存写入的来源：Anthropic 原生接入取 `message_start` 的 `cache_creation_input_tokens`；OpenAI 兼容接入读 `prompt_tokens_details.cache_write_tokens`，ZenMux GPT 与 Kimi 会报，DeepSeek 与百炼不报。Agent 侧追踪层每次调用放一个接收器（`AgentTraceContextKeys.CACHE_WRITE_SINK`），模型适配层收尾时写回：主循环的流式调用经 Reactor 上下文传，Anthropic 适配器与 `OpenAIStreamCompletionTransport` 都认；压缩摘要与记忆 Judge 走非流式，OpenAI 兼容经 OTel 上下文传给 `execute`（靠官方中间件注册的调度钩子带到模型线程），Anthropic 读响应元数据。infra-ai 侧在 `writeUsage` 里直接读。

`gen_ai.provider.name` 两种口径：Agent 侧按客户端协议记 `openai` / `anthropic`；infra-ai 记配置里的供应商 ID（`bailian`、`deepseek`、`zenmux`），它标明这笔调用由谁计费。

身份：只在根上写一次（Agent 运行根由 `AgentRunTracer.writeIdentity` 写，后台 Judge 根由 `AgentMemoryJudgeTracer` 写），其余节点由 `AgentIdentitySpanProcessor` 在 span 启动时从父节点抄 `langfuse.user.id`、`langfuse.session.id`、`ragent.task.id`、`ragent.reply_to.message_id`、`ragent.confirm.message_id`。不在节点上各写一遍：漏一处那一层就查不到，抄是唯一不会漏的写法。

回读：本机 Langfuse v4 的 `/api/public/traces`、`/observations`、`/sessions` 都返回 not available，只有 `/api/public/v2/observations` 能用，按 `sessionId` 过滤一次就能拿全；要用量与属性得带上 `fields=core,basic,time,usage,metadata,model`。

没覆盖的：入口审核用阿里云安全护栏时的调用（不经模型客户端，按次计费，`input_guard` 下没有 generation）。

## 排查漏答：顺着一条 trace 读检索链路

rag 阶段的条数总是记；子题、意图、选库原因与段的定位信息跟着 capture-content 才记（`KnowledgeSearchSpans.configure` 由追踪装配推过去），资料原文只在 `search_knowledge` 的输出里。以「回答漏了换货期限」为例：

1. `query_rewrite` 的输出：有没有一道子题在问期限；`fallback=true` 表示改写不可用、用原问题兜底。
2. `classify #N`（每道子题一个，挂在 `intent_resolve` 下，它的那次模型调用也挂在它下面）：输入是子题，输出是分类器保留的意图与分数（≥0.35）。节点 ERROR 表示分类调用或解析失败、降级为空；节点正常而输出为空，表示这道题没有保留下来的意图候选。
3. `retrieve #N` 的输入：这道子题走定向还是全局，`reason` 说明原因——`no_qualified_intent`（没有 ≥0.4 且绑了库的意图，0.38 分的候选会出现在分类结果里，但在这里不算合格）、`below_threshold`（最高合格分低于定向阈值 0.6）、`collections_inactive`（意图绑定的库都已失效）、`confident`；以及合格意图和实际查的主库、补充库。
4. `rerank`：输入是送进重排的段（文档名、段号、召回分），输出是留下的段与重排分。同一子题的召回被采用、且 `channel vector` 的 `chunk_count` 等于 `rerank` 的 `input_count` 时，才能拿这份名单核对目标段：不在输入里是没召回，在输入里不在输出里是重排没选上，在输出里而 `retrieve #N` 的 `chunk_count` 为 0 是被证据门整批丢弃。条数缺失或对不上、目标段又不在名单里，结论是去向未知。当前只开向量通道，两边条数相等。名单受候选上限约束（`rerank-candidate-limit` 默认 40 段，每段只记文档名、段号与分数，约三千字符），远低于属性长度上限，不会被截断；候选上限调到数百段以上时再给这份名单加截断保护。
5. `search_knowledge` 的输出：工具交回了哪些资料。
6. 模型有没有收到要看之后那次 `chat` 的输入：确认里面有这段依据、而最终回答漏了，才是「收到了但答漏」；输入没采集，或相关部分被截断（溢出时序列化器会标出来），结论记为未知。

guidance 不用单独记：给了澄清时 `search_knowledge` 的输出就是澄清话术、后面没有 `retrieve`；调了模型判断时 guidance 下有 `ambiguity_check`；两样都没有就是跳过了。flush_memory 依据的用户消息是各节点上的 `ragent.reply_to.message_id`，实际改了什么在工具输出里逐条列着。

## 看着重复但要留的


`gen_ai.tool.call.arguments` 与 `gen_ai.tool.call.result` 在真实数据里查不到，容易当死代码。实际是被 `langfuse.observation.input / output` 遮住了——单独送这两把键也能把 input / output 列填满。而且两族键内容不等价：`langfuse.observation.output` 走 `toolOutcome()`，成功失败都带正文；`gen_ai.tool.call.result` 走 `toolResult()`，按规范只在成功时写。留着相当于一份备份。

每个 span 上都带 user 和 session 不是冗余——Langfuse 不回填父节点的这两项，缺了的那一层在 observation 级过滤里查不到。官方文档也是这么要求的。它们由身份处理器抄下来，别为了省属性把处理器摘掉。

`gen_ai.provider.name`、`gen_ai.request.stream`、`gen_ai.tool.type`、`ragent.tool.span_scope`、`ragent.contract.version` 五个取值恒定，各一行。前三个 GenAI 规范必填，后两个给查询侧留的判别位。区分度为零但也不占什么。

## 什么情况下要改回来


上面的前提是只往 Langfuse 报。换 Jaeger、Tempo、Grafana 这类后端的话 span event 是一等公民，`ragent.tool.short_circuited` 上的 `masked_by`、逐条 error source 这类 span event 能正常显示，值得加回来。换之前先在新后端上量一遍。

`gen_ai.tool.call.arguments / result` 反过来——正因为可能换后端才留着，规范键换谁都认。

## 给工具配重试之前


`AgentToolBodyTracer.trace()` 包在 `ToolExecutor.applyRetry` 的内侧——四把工具的调用点都是 `return AgentToolBodyTracer.trace(this, param, () -> ...)`。重试即重订阅，`Mono.deferContextual` 的体会重跑一遍，于是同一次工具调用建出第二个 `execute_tool` span。起止时刻更麻烦：`facts.markStarted/markEnded` 用的是 `compareAndSet(0L, ...)`，第二个 span 会套用第一次尝试的区间，时间轴上两个节点重叠。

现在不触发，因为全项目没有一处配 `ExecutionConfig.maxAttempts`，而 `applyRetry` 在 `maxAttempts == null || <= 1` 时直接原样返回。哪天要给工具配重试，先把这个 span 的重订阅处理掉再配。

模型侧的重试不归这个包管，但别当它不存在。有效配置由三段拼出来：

- `OpenAIChatModel.Builder.build()` 调 `ModelUtils.ensureDefaultExecutionConfig`，把 `ExecutionConfig.MODEL_DEFAULTS` 装进模型的 `defaultOptions`：5 分钟超时、3 次尝试、`retryOn` 取 `RETRYABLE_ERRORS`
- `ReActAgent.buildGenerateOptions()` 每次调用另建一份 `executionConfig`，只填 `maxAttempts(modelConfig.maxRetries())`，其余留空
- `OpenAIChatModel` 里是 `mergeOptions(options, configuredOptions)`：调用级是 primary，模型默认是 fallback，`mergeConfigs` 逐字段取非空

所以真正生效的是**调用级的尝试次数 + 模型默认的其余各项**：`agent.max-retries` 配 N，就是“N 次尝试，仅对 429 / 5xx / `TimeoutException` / `IOException` 重试”，既不是 `MODEL_DEFAULTS` 那个 3，也不是所有异常。

**要关只能改 `agent.max-retries`。**给 `OpenAIChatModel.defaultOptions` 配 `maxAttempts(1)` 是无效的：它是 fallback，被调用级那份原样盖掉，改了等于没改。还要留意这个字段名叫 retries、值却直接喂给 `maxAttempts`，语义是“含首次的总次数”，且 `ModelConfig` 校验必须大于 0，所以 1 就是“不重试”的地板值。

要紧的是 `retryWhen` 加在整条 `doStream0` 之上，位置在 `onModelCall` 之下，不管流已经吐过多少 chunk，出错就重订阅。断网、读超时、半程 5xx 都在可重试之列，于是下游收到“前半截 + 完整第二遍”——累加的不只是追踪 Middleware 的缓冲，还有框架的 `transformedText` 与 `ReasoningContext`、SSE 增量、落库正文。追踪如实反映了框架手里那份已被污染的状态，**改这个包等于把证据擦掉**。所以 `agent.max-retries` 保持 1，等实现“仅在首个 chunk 之前允许重试”再放开。
