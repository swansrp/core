# core/llm — langchain4j 基础框架模块

为业务模块提供开箱即用的大模型调用基础设施：**配置热刷新模型**、**流式生成稳定性包装**、**输出清洗**。本模块不依赖任何业务表和业务类，通过 `ModelConfigProvider` 接口把"配置从哪来"留给业务侧实现。

基于 langchain4j `0.33.0`（`langchain4j` + `langchain4j-open-ai`），兼容一切 OpenAI 协议的模型服务（DashScope、vLLM、Ollama 等）。

## 模块结构

```
com.bidr.llm
├── provider
│   └── ModelConfigProvider          模型配置提供者接口（业务侧实现）
├── model
│   ├── RefreshableChatModel         可热刷新的同步模型（实现 ChatLanguageModel）
│   ├── RefreshableStreamingChatModel 可热刷新的流式模型（实现 StreamingChatLanguageModel）
│   ├── RawSseStreamingChatModel     自建流式客户端（reasoning 分流、错误必达、thinking_budget 截断旋钮）
│   ├── RawSyncChatModel             自建同步工具客户端（extraBody 透传扩展参数、max_tokens 下限、审计 trace）
│   ├── StreamingProgressChatModel   流式转同步门面（live 进度上屏 + 首 token 前降级同步）
│   └── LiveModelFactory             流式进度模型装配工厂（Bean）
├── execute
│   ├── StreamingContentExecutor     流式生成稳定性包装器（@Service，自动装配）
│   └── ModelOutputSanitizer         模型输出清洗静态工具
├── sse
│   ├── SseStreamingResponseHandler  langchain4j 流式回调 → SseEmitter 桥接器（真 SSE 推流）
│   └── LlmChatDemoController        三种拿数据方式的内置示例接口（可用 llm.chat-sse.enabled=false 关闭）
├── provider
│   └── DbAwareModelConfigProvider   sys_config 数据库配置 → yaml → 默认模型的三级回落实现（支持 VISION purpose）
└── store
    ├── StreamAnswerStore            流式回答状态存储接口
    ├── StreamAnswerState            回答状态快照（content/finish/extra）
    ├── RedisStreamAnswerStore       Redis 实现（带写入节流，类路径有 core/redis 时自动装配）
    └── InMemoryStreamAnswerStore    内存兜底实现（类路径无 core/redis 时自动装配，单实例适用）
```

## 模型层客户端一览（选型先看这张表）

四个客户端 = 两条协议实现 × 同步/流式；另有门面与工厂负责装配（不发 HTTP）。

| 客户端 | 协议实现 | 能力 | 什么场景用它 | 入口 |
|---|---|---|---|---|
| `RefreshableChatModel` | 库原生 `OpenAiChatModel` | 同步、支持 tools、配置热刷新 + 用户级 Key 隔离 | 常规同步调用（摘要/抽取/单轮问答），**不需要**网关扩展参数 | §3 建 Bean；`generate(prompt)` / `generate(messages, toolSpecs)` |
| `RefreshableStreamingChatModel` | 库原生 `OpenAiStreamingChatModel` | 流式回调（`StreamingResponseHandler`），无 tools | 要库原生流式回调的链路（FlowEngine 节点 / `StreamingContentExecutor`）；框架已设为默认 Bean | §3；注入 `StreamingChatLanguageModel` |
| `RawSseStreamingChatModel` | **自建** okhttp SSE | reasoning 分流、错误必达、`thinking_budget` 截断 | 要思考过程上屏 / 要截断思考长尾 / 不能接受库原生流式丢 `content=null` delta 与吞 `onError` | §7.2 经 `LiveModelFactory.build(...)`（推荐）；或直接构造 + `generate(messages, specs, listener)` |
| `RawSyncChatModel` | **自建** okhttp 同步 | 支持 tools、`extraBody` 透传网关扩展参数、`maxTokens` 下限、思考 token 落 trace | 同步工具循环（`ToolAgentRunner`）/ 同步调用要带网关扩展参数 / 要思考 token 审计 | §7.3；构造后交给 `ToolAgentRunner.run(...)` |

两个"上层建筑"**不发 HTTP**，只做组合：`LiveModelFactory`（流式链路唯一装配入口，携 live 回调与 `thinkingBudget`）、`StreamingProgressChatModel`（流式转同步门面 + 进度上屏 + 首 token 前降级同步）。

**为什么会有"自建"客户端**：库原生客户端的请求体字段集固定，网关扩展参数（思考开关 `enable_thinking`、`reasoning_effort` 等）没有入口——langchain4j 0.33 无 `customParameters`（官方该能力要 1.2.0-beta8+ / Java 17），builder 只有 `customHeaders`，装不了 body 参数。自建客户端自己拼体、自己发请求，把"能不能带扩展参数"还给业务；框架只透传不解释语义。

## 快速接入

### 1. 加依赖

```xml
<dependency>
    <groupId>com.bidr</groupId>
    <artifactId>llm</artifactId>
    <version>${jarVersion}</version>
</dependency>
```

应用扫描基包为 `com.bidr` 时（继承 `BaseApplication` 即是），`StreamingContentExecutor` 会自动注册为 Bean，无需额外配置。

### 2. 实现 ModelConfigProvider

告诉框架"某个用途（purpose）的模型配置是什么"。配置可以来自数据库、yaml 或配置中心：

```java
@Service
public class MyModelConfigProvider implements ModelConfigProvider {

    @Override
    public String getBaseUrl(String purposeType) { ... }

    /** userId 可为 null，回退策略由实现决定（如返回系统默认 Key） */
    @Override
    public String getApiKey(String purposeType, Long userId) { ... }

    @Override
    public String getModelName(String purposeType) { ... }

    @Override
    public long getTimeoutSeconds(String purposeType) { ... }

    /**
     * 配置签名（不含 Key）。签名变化 = 配置变化 = 触发底层模型重建。
     * 建议拼接 baseUrl/modelName/timeout 等所有会影响连接的字段。
     */
    @Override
    public String getConfigSignatureWithoutKey(String purposeType) { ... }
}
```

purpose 是开放字符串，由业务自行定义（如 `GENERATION`、`FILE_EXTRACT`），不预设取值。

参考实现：`mcp-bid` 的 `BidModelConfigProvider`（数据库双表 + ConcurrentHashMap 缓存 + 用户组 Key 解析）。

### 3. 装配模型 Bean

```java
@Configuration
public class MyLlmConfig {

    @Value("${mcp.xxx.llm.max-attempts:1}")
    private int maxAttempts;
    @Value("${llm.proxy.enable:false}")
    private boolean proxyEnable;
    @Value("${llm.proxy.host:}")
    private String proxyHost;
    @Value("${llm.proxy.port:0}")
    private int proxyPort;

    @Bean
    public ChatLanguageModel chatModel(MyModelConfigProvider provider) {
        // userIdSupplier 每次调用时取值，用于按用户隔离 Key；无用户概念时传 () -> null
        return new RefreshableChatModel(provider, "GENERATION", maxAttempts, buildProxy(), AccountContext::getUserId);
    }

    @Bean
    public StreamingChatLanguageModel streamingChatModel(MyModelConfigProvider provider) {
        return new RefreshableStreamingChatModel(provider, "GENERATION", buildProxy(), AccountContext::getUserId);
    }

    private Proxy buildProxy() {
        if (!proxyEnable || !StringUtils.hasText(proxyHost) || proxyPort <= 0) {
            return null;
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxyHost, proxyPort));
    }
}
```

拿到的 Bean 就是标准的 langchain4j `ChatLanguageModel` / `StreamingChatLanguageModel`，直接 `model.generate(prompt)` 使用。

**热刷新机制**：每次调用前，包装器会取 `userId + 配置签名 + 用户 Key` 作为缓存键；管理端改了配置或用户换了 Key，下一次调用自动重建底层 `OpenAiChatModel`，**无需重启应用**。缓存上限 256 个实例，超限整体清空重建。

### 4. 流式长文本生成（可选）

裸调流式接口在断流、卡住、超时场景下会让任务挂死。`StreamingContentExecutor` 封装了完整兜底：

```java
@Autowired
private StreamingContentExecutor streamingContentExecutor;

String content = streamingContentExecutor.generateContent(
        sectionId,                    // 内容标识，仅用于日志
        sectionTitle,                 // 内容名称，仅用于日志
        prompt,                       // 提示词
        streamingChatModel,           // 流式模型（主）
        chatModel,                    // 同步模型（流式失败时自动降级）
        () -> taskService.isCanceled(taskId),   // 取消检查，每 3 秒轮询
        draft -> pushToFrontend(draft),         // 草稿回调，每个 token 触发（打字机效果）
        ModelOutputSanitizer::sanitize);        // 最终内容清洗函数
```

内置行为：

| 场景 | 行为 |
|---|---|
| 正常生成 | 每个 token 累积后回调 `draftUpdater`，完成后经 `finalNormalizer` 清洗返回 |
| 断流（已有内容但 15s 无新 token） | 不报错，按当前草稿收口返回 |
| 流式调用抛异常 | 自动降级到同步模型重新生成 |
| 总时长超 1 小时 | 抛 `IllegalStateException("流式生成超时")` |
| `cancelChecker` 返回 true / 线程被中断 | 抛 `InterruptedException("任务已取消")` |

### 5. 输出清洗

`ModelOutputSanitizer.sanitize(text)` 静态方法，可单独使用：移除模型误输出的 `<think>`/`<thinking>` 标签、英文推理前缀（`Here's a thinking process:` 等）、多余空白行。

### 6. 流式回答状态存储（可选）

用于"生产端持续写入、消费端按需读取"的**拉模式**场景（如三方平台刷新回调、前端轮询、SSE 断线重连补发）。真 SSE 直推场景（见第 7 节）不需要本能力，内容直接流过连接不落地。

存储实现按类路径自动二选一，业务代码只注入接口，部署形态变化不改代码：

| 部署形态 | 实现 | 装配条件 |
|---|---|---|
| 多实例 / 请求会打到不同节点 | `RedisStreamAnswerStore` | 类路径存在 core/redis |
| 单实例且允许重启丢流 | `InMemoryStreamAnswerStore` | 类路径不存在 core/redis |

```java
@Autowired
private StreamAnswerStore streamAnswerStore;

// 生产端：流式回调里持续写入（覆盖式全量内容）
streamAnswerStore.updateContent(streamId, currentFullText, false);
// 结束时写终态（终态写入永不被节流跳过）
streamAnswerStore.updateContent(streamId, finalText, true);

// 消费端：按需读取当前状态
StreamAnswerState state = streamAnswerStore.getState(streamId);
```

Redis 实现内置**写入节流**：中间态更新距上次写入不足 `min-write-interval-ms` 时跳过（内容是全量覆盖，下次写入不丢数据），避免长文场景每个 token 写一次 Redis 打爆带宽。业务扩展数据（如图片列表）自行序列化后放 `StreamAnswerState.extra`。

仅使用本能力、不用 langchain4j 模型的模块，加依赖时可排除 `dev.langchain4j` 的两个构件（参考 `mcp-wechat/pom.xml`）。使用方：`mcp-wechat` 企微 AI 机器人（FastGPT 流式回答 + 企微 stream 刷新回调）。

### 7. SSE 聊天推流与内置示例接口（可选，Web 应用）

**一句话判断法（怎么选拿数据的方式）：**

| 问自己 | 答案 | 结论 |
|---|---|---|
| 消费端能和生产端保持同一条连接吗？ | 能（浏览器直连你的服务） | 方式一，不需要 store |
| 不能保持连接，读的人是自己前端？ | 是，且单实例部署 | 方式二 + 内存版 |
| 同上，但多实例部署？ | 是 | 方式二 + Redis |
| 读的人是第三方服务器（回调）？ | 是 | 方式三，基本必 Redis |

框架内置示例 Controller `LlmChatDemoController`（引入 llm 依赖即生效，取应用中唯一的 `StreamingChatLanguageModel` Bean；`llm.chat-sse.enabled=false` 可关闭），三种方式各有端点：

| 方式 | 端点 | 说明 |
|---|---|---|
| 一：真 SSE 直推 | `GET/POST /web/api/llm/chat/sse` | 连接保持，token 直接流过连接不落地 |
| 二：轮询 | `POST /chat/poll/start` 发起拿 streamId；`GET /chat/poll/{streamId}` 定时取状态 | 跨请求靠 `StreamAnswerStore` 存中间态 |
| 三：回调刷新 | `POST /chat/callback`（body 带 streamId） | 模拟三方服务器来拉，生产端与方式二共用 |

方式一的桥接由 `SseStreamingResponseHandler` 完成（langchain4j 回调 → Spring `SseEmitter`），事件协议：

| 事件 | data | 说明 |
|---|---|---|
| `delta` | token 增量片段 | 前端按序拼接即可实现打字机效果 |
| `done` | 完整内容 | 生成结束，连接随后关闭 |
| `error` | 错误信息 | 生成失败，连接随后关闭（不走容器错误页） |

自己业务 Controller 里写方式一只需三行：

```java
@GetMapping(value = "/chat/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public SseEmitter chat(@RequestParam("prompt") String prompt) {
    SseEmitter emitter = new SseEmitter(0L);   // 0 = 不限时，由生成结束/失败关闭
    streamingModel.generate(prompt, new SseStreamingResponseHandler(emitter));
    return emitter;                            // generate 立即返回，token 在回调线程中推送
}
```

前端接法一：`EventSource`（浏览器原生，仅支持 GET）：

```js
const es = new EventSource(`/web/api/llm/chat/sse?prompt=${encodeURIComponent(prompt)}`);
es.addEventListener('delta', e => { output += e.data; render(output); });
es.addEventListener('done',  e => { render(e.data); es.close(); });
es.addEventListener('error', e => { showError(e.data); es.close(); });
```

前端接法二：`fetch` + ReadableStream（POST 带 body，实际聊天场景用这种）：

```js
const resp = await fetch('/web/api/llm/chat/sse', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ prompt })
});
const reader = resp.body.getReader();
const decoder = new TextDecoder();
let buffer = '';
while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    // SSE 帧以空行分隔，逐帧解析 event/data 字段
    const frames = buffer.split('\n\n');
    buffer = frames.pop(); // 末尾可能是不完整帧，留到下轮
    for (const frame of frames) {
        let event = 'message', data = '';
        for (const line of frame.split('\n')) {
            if (line.startsWith('event:')) event = line.slice(6).trim();
            else if (line.startsWith('data:')) data += line.slice(5).trim();
        }
        if (event === 'delta') { output += data; render(output); }
        else if (event === 'done') render(data);
        else if (event === 'error') showError(data);
    }
}
```

方式二前端接法（轮询）：

```js
const streamId = await fetch('/web/api/llm/chat/poll/start', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ prompt })
}).then(r => r.text());

const timer = setInterval(async () => {
    const state = await fetch(`/web/api/llm/chat/poll/${streamId}`).then(r => r.json());
    if (!state) return;              // 未就绪或已过期
    render(state.content);
    if (state.finish) clearInterval(timer);
}, 2000);
```

注意：`spring-webmvc` 在本模块中是 optional 依赖，仅 Web 应用可使用本能力（应用自身必有 spring-web，无需额外加依赖）。若前后端之间有 Nginx，需为 SSE 路径关闭缓冲（`proxy_buffering off`），否则流会被攒包。

### 7.1 通用 SSE 事件发送器（SseEventSender，前身 FlowSseSender）

任何 SSE 链路（编排/工具循环/单次长生成，不限 flow 形态）的推送不直接裸用 `SseEmitter`，统一经
`SseEventSender`：逐行拆发（换行不截断事件）、线程安全（心跳线程与业务执行线程可并发写）、断连
静默跳过、重复 complete 静默。七事件协议常量定义在本类，流式结点与前端按名分发：

| 事件 | data | 说明 |
|---|---|---|
| `conv` | 对话标识 | 流式链路发起时先于 delta 下发，新对话在此创建并回传 |
| `delta` | token 增量片段 | 前端按序拼接 |
| `tick` | 活性心跳（如已耗时秒数） | 周期推送，前端分辨「死了还是想着」；data 由心跳供给函数计算 |
| `spec` / `msgid` / `done` / `error` | 见类注释 | 编排指令/消息标识/正文完成/失败 |

**活性心跳（AI 接口禁裸转圈的框架机制）**：思考类模型首应答 token 可达 10s+，期间业务线程
阻塞在网关读上无法自发信号——`startHeartbeat(intervalSeconds, dataSupplier)` 用独立 daemon
线程周期推 `tick`，是唯一活性证明；连接 complete/断开后自动停跳，返回句柄可提前停。

```java
// 典型接入（资产编辑页 AI 补全网形态）：后台线程生成，心跳+增量+终态三路下推
SseEventSender sender = new SseEventSender(emitter);
long begin = System.currentTimeMillis();
sender.startHeartbeat(2, () -> String.valueOf((System.currentTimeMillis() - begin) / 1000));
executor.submit(() -> {
    try {
        JsonNode node = doGenerate(partial -> sender.send(SseEventSender.EVENT_DELTA, partial));
        sender.send(SseEventSender.EVENT_DONE, node.toString());
    } catch (Exception e) {
        sender.send(SseEventSender.EVENT_ERROR, e.getMessage());
    } finally {
        sender.complete();   // 连带停跳
    }
});
```

### 7.2 流式进度模型工厂（LiveModelFactory Bean）

「自建 SSE 客户端（解析 reasoning_content，绕开 langchain4j 0.33 流式缺陷）+ 同步回落」双通道
模型的统一装配点，代理/重试口径随 Bean 固化（`llm.proxy.*` / `llm.chat.max-attempts` 同源）；
网关不支持 stream 时首应答 token 前自动降级同步重试而非整链报错。业务侧只注入 live 回调与用途：

```java
@Autowired
private LiveModelFactory liveModelFactory;

// AGENT 用途独立长超时；live 回调收流式帧；无 Provider 时懒回落同步模型（无进度）
ChatLanguageModel model = liveModelFactory.build(
        DbAwareModelConfigProvider.PURPOSE_AGENT,
        partial -> pushLive(partial),
        () -> requireSyncModel());
String answer = model.generate(prompt);
```

### 7.3 同步工具模型（RawSyncChatModel）：要给网关带扩展参数时用

**先选型**——三种同步模型取用方式，按"要不要给请求体加网关扩展字段"决定：

| 场景 | 用哪个 | 说明 |
|---|---|---|
| 常规同步调用、不需要扩展参数 | 默认 `ChatLanguageModel` Bean（`RefreshableChatModel`） | 库原生客户端，配置热刷新 + 用户级 Key 隔离开箱即用 |
| 同步**工具循环**（`ToolAgentRunner`）且要带网关扩展参数 | `RawSyncChatModel` | 自建客户端，`extraBody` 任意透传（思考开关、`reasoning_effort` 等） |
| 流式 + 进度上屏 | `LiveModelFactory.build(...)` | 见 7.2，走自建 SSE + live 回调 |

**为什么库原生客户端做不到**：`OpenAiChatModel` 的请求体字段集固定，langchain4j 0.33 没有 `customParameters`（官方该能力要 1.2.0-beta8+ / Java 17），builder 只有 `customHeaders`——header 装不了 body 参数。同理，思考型模型的思考开关（`enable_thinking=false`）在库原生链路上**没有入口**。

```java
// 同步工具循环用模型：显式关思考（后台任务）+ max_tokens 保下限 + 5xx 退避重试 + 思考 token 落审计
ChatLanguageModel agentModel = new RawSyncChatModel(
        myModelConfigProvider,          // 配置来源（同 Refreshable 系列，可继续用业务实现）
        "AGENT",                        // purpose：独立超时口径
        buildProxy(),
        Collections.singletonMap("enable_thinking", Boolean.FALSE),  // extraBody：框架不解释语义，原样透传
        512,                            // maxTokens：null/非正=不携带；思考型模型小上限会空产出
        3,                              // maxAttempts：仅 5xx/网络异常重试，4xx 立即失败
        line -> auditLog(line)          // trace：每次调用一行（含「思考tokens=N」「工具=N」「耗时」），可落库
);

// 它实现标准 ChatLanguageModel，直接交给框架工具循环
AgentLoopResult result = new ToolAgentRunner().run(agentModel, systemPrompt, userPrompt,
        Arrays.asList(new MyTools()), new AgentLoopOptions(), listener);

// （可选）L1 上下文预算治理：两开关默认 0=全关，关闭态行为与改造前逐条一致；
// 正值覆盖 sys_config（AGENT_CONTEXT_TOKEN_BUDGET / AGENT_TOOL_RESULT_OFFLOAD_CHARS 等，见 AgentContextBudget）。
// **任何链路零改动即生效**（A10）：超大工具结果入场换「预览+tool_call_id 句柄」指针，token 预算与条数窗口取更严者。
// 句柄有两个来源，二者由同一判据 recallUsable 开启——不会出现"给了句柄但工具没注册"的半开态：
// ① 窗内指针首行 tool_call_id=；② token 预算驱逐后进入探索摘要的行尾「（句柄=…）」（摘要头部另有一行调法指引）。
// 取回靠内建 recallToolResult，两级通道：会话事件流优先（跨 run/跨实例可捞，须 AgentSessionContext.loopListener()）
// → 框架自带的 run 作用域缓冲兜底（仅本次 run 可捞，容量 AGENT_TOOL_RECALL_BUFFER_CHARS 默认 120000 字，
// 超容量按插入序挤出最旧句柄，被挤出的回捞返回"未找到"）。裸 listener 链路即走兜底这条路径。
AgentLoopOptions governed = new AgentLoopOptions(30, 20);
governed.setContextTokenBudget(24000);      // 估算 token 上限（ContextTokenEstimator，只高不低）
governed.setToolResultOffloadChars(4000);   // 超过 4000 字的工具结果入场卸载
```

| 行为 | `RawSyncChatModel` | 库原生（`RefreshableChatModel`） |
|---|---|---|
| 请求体扩展字段 | `extraBody` 任意透传（保留字段 model/messages/tools 以核心组装为准） | 无入口 |
| 错误可见性 | 非 2xx 带**网关原始响应体**直抛；4xx 不重试、5xx/网络异常退避重试 | 经库层包装；重试由库内部完成 |
| 思考 token 审计 | 从 `usage.completion_tokens_details.reasoning_tokens` 取回，落 trace（核对"该关思考的任务确实没思考"） | 不可见 |
| 工具调用 id | 网关未回 id 时按序合成（回填结果需 id 对齐） | 由库处理 |
| 多模态消息 | **显式抛异常**（不静默丢图）；多模态链路需另行适配 | 支持 `ImageContent` |
| 流式 | 不支持（同步专用，流式用 7.2） | 同步专用 |

**测试分工（测试只负责断言，选型与调用以本文档为准）**：`RawSyncChatModelTest` 离线回归——请求体/序列化/失败分类三类断言 + 本地 `HttpServer` 端到端（不引新依赖），CI 必跑；`RawSyncChatModelIT` 真调验收——工具循环端到端与 trace 字段，`LLM_IT=1` + 网关环境变量才跑（详见类注释跑法）。

**配置热刷新**：与 `RawSseStreamingChatModel` 同口径——每次调用从 `ModelConfigProvider` 取配置，连接参数（baseUrl/model/timeout/apiKey）签名变化时自动重建 HTTP 客户端，无需重启。

### 8. 文件解析为 Markdown（已整体迁出本模块）

🔴 **M16 修复轮（2026-10-21）定案：本模块＝纯模型层。** 文件 → Markdown 的全部件
（入口 `FileMarkdownService`、DTO `VisionModelConfig`、内置解析腿 POI/PDFBox/Jsoup/多模态、
五槽 SPI 门面 `DocumentProcessor`、MinerU 增强腿、`read_file` agent 工具）住在
**core `tool/document`**（artifactId `document`），正源见 `tool/document/doc/接入说明.md`。

搬家前后**行为与出参逐字不变**（golden 对照测试随件搬到 document，`FileMarkdownServiceGoldenTest`），
调用方要改的只有 import：

| 旧（已删） | 新 |
|---|---|
| `com.bidr.llm.parse.FileMarkdownService` | `com.bidr.document.FileMarkdownService` |
| `com.bidr.llm.parse.VisionModelConfig` | `com.bidr.document.VisionModelConfig` |
| `com.bidr.llm.parse.DocumentTranscriber`（老口） | **已撤**——转录腿一律实现 `com.bidr.document.spi.TranscribeStep`，选型键 `tool.document.transcriber` |
| `com.bidr.llm.agent.FileMarkdownTool` | 2026-11-05 曾迁 `com.bidr.document.agent.FileMarkdownTool`；**2026-11-07 C′ 已回迁**本模块 `com.bidr.llm.document.FileMarkdownTool` |

依赖方向沿革：M16 时为单向 `document → llm`；**2026-11-05 SPI 反转后为单向 `llm → document`**（本模块取
document 的 `VisionConfigProvider` / `FileMarkdownService` 等供给面；反向有 `LlmLayeringGuardTest`
钉着，import 与 pom 两个面都扫）。所以：

- **只要模型层** → 引 `com.bidr:llm` 即可，不会被拖进 POI/PDFBox/MinerU；
- **要文件解析** → 另引 `com.bidr:document`（自动装配把入口 Bean、视觉适配器、read_file 工具一次装齐）；
- **多模态配置口径不变**（仍归本模块）：调用时显式传入 `VisionModelConfig` → sys_config 数据库参数
  （`VISION_BASE_URL` / `VISION_API_KEY` / `VISION_MODEL_NAME` / `VISION_TIMEOUT_SECONDS`，已注册为 `LlmParam`）
  → `llm.vision.*` yaml（见配置表）；多模态调用的代理同样复用 `llm.proxy.*`。

## AgentLoopOptions 全字段速查（工具循环治理面）

`ToolAgentRunner.run(...)` 的治理面＝`AgentLoopOptions`（**代码级 API，非部署配置**——各业务链按自己
节奏显式装配；部署侧灰度键逐键明细见 `doc/模块配置项归位与优先级.md` llm 节）。逐字段语义以类注释为正源，本表供速查：

| 字段 | 出厂默认 | 语义 |
|---|---|---|
| `maxRounds` | 30 | 轮次上限；触顶走续期/收口流程 |
| `memoryWindow` | 60 | 工具记忆滑窗（条数驱逐；**不作用于主干**，主干只受 token 预算管） |
| `pinnedTools` | 空 | 钉窗工具集：「AI 调用↔结果」消息对永不驱逐（如 askUser 的用户已确认口径） |
| `askBeforeCloseout` | true | 触顶先合成 askUser 问「继续/结束」（未注册 askUser 自动跳过；只作用轮次触顶） |
| `roundExtension` / `maxRoundExtensions` | 12 / 1 | 续期一次授予轮数 / 续期次数上限（每次续期须用户真人确认） |
| `budgetSeconds` | 0（不限） | 会话总时间预算；超限直接走收口（续轮救不了时间预算） |
| `budgetExemptTools` | 空 | 时间预算豁免集：交互等待类（askUser）不计入，防「等用户归来即强制收口」 |
| `roundExemptTools` | 空 | 轮次豁免集：整轮只调这些工具＝不消耗轮次配额（时间预算仍兜底防无限仪式） |
| `cachedTools` | 空 | 同参缓存集：同名+同参直接回缓存零执行（只登记只读探索类，副作用工具严禁） |
| `closeoutKeepTools` | 空 | 触顶收口仍带规格的工具（save/finish 落库类；探索类严禁登记——收口的意义是终结探索） |
| `closeoutMaxRounds` | 3 | 收口段保留工具执行批数上限，到顶无工具面强制直出（3=save→finish→askUser 三连够用） |
| `contextTokenBudget` | 0（关） | 🔴 开关键：上下文 token 预算（估算，只高不低）＝驱逐摘要带句柄＋注册回捞工具 |
| `toolResultOffloadChars` | 0（关） | 🔴 开关键：入场卸载阈值（字）＝超长工具结果入场换「预览+tool_call_id 句柄」指针 |
| `failureBreaker` | null | 失败分类熔断器（业务注入的策略对象，**非运维配置项**） |

**开关键 vs 闸门键取值通识**（机制正源＝`AgentContextBudget`，六键出厂值见 `doc/模块配置项归位与优先级.md` llm 节）：

- 取值优先序＝**代码 `set` 正值 > sys_config 库值 > 出厂默认**——代码 set 正值后 sys_config 对该链
  **失效（填 0 也关不掉，想关只能改代码）**；要保留运维灰度能力的链就不要在代码里 set。
- 开关键（`contextTokenBudget` / `toolResultOffloadChars`）出厂 0＝全关：关闭态逐字符不变
  （I9，budget-0 一致性测试守卫）；0 时回落 sys_config（默认亦 0）。
- 闸门键（预览 1000 / 回捞次数 3 / 回捞字符 20000 / 缓冲 120000）出厂即保守可用值：
  库值填 0/非法**回落默认而非关闭**（防误配失控；整体关闭只认开关键置 0）。
- 回捞工具注册与摘要写句柄同源一刀（`recallUsable`＝任一开关键 > 0）：
  不会出现「有句柄没工具 / 有工具没句柄」半开态；默认态 specs 与关闭期逐条一致。

## 框架自带 agent 工具（本模块 6 类 11 只，挂进工具清单即用）

core/llm 的 agent 包自带一组**纯通用工具**（业务零绑定），业务 agent 把实例加进工具清单即可；
能力目录登记在 agent-console 的 `LlmCapabilityPackageConfig`（`file-read` 等 6 包），
名字对账有反射守卫测试钉死。共同语义：

- **失败回文本不抛**（模型可自纠重试）——拒绝/失败一律返回可读文本，不抛异常打断循环；
- **分页语义统一**（`PagedText`）：offset/长度归一＋**长度硬上限**（模型请求再大也收口，防自放大灌爆上下文）
  ＋注记带下一页 offset 指令（模型照抄续读，不用自己算数）；默认页长/上限是调用方策略；
- **谁挂谁登记**：类在 core 不等于目录里就有——业务面自己决定挂不挂、挂了在自己模块登记能力包
  （墨枢 writer 的 `suggest_next_steps` 就是这形态）。

| 工具类 | @Tool | 用途 | 会话态 |
|---|---|---|---|
| `AgentAskUserTool` | `askUser` | 真歧义交用户决策（阻塞等答/超时自决/停止打断） | 是（传 `AgentSessionContext` 或 `Awaiter`） |
| `NextStepTools` | `suggest_next_steps` | 收口前给 1-3 条可点下一步候选（emit 事件，前端渲染，点哪条发回那句原文） | 是 |
| `AgentPlanTools` | `submitPlan` / `startPlanItem` / `donePlanItem` | 计划台账：拆待办→开工→勾完（只动会话运行态） | 是 |
| `AgentToolRecall` | `recallToolResult` | 按 `tool_call_id` 回捞被上下文治理卸载/驱逐的工具结果原文 | 否 |
| `ExternalRuntimeTools` | `submitExternalTask` / `waitExternalTask` / `queryExternalTask` / `readExternalTaskResult` / `cancelExternalTask` | 沙箱/外部 agent runtime 的派发与终态（有界等待，不在 @Tool 里同步挂分钟级） | 混合 |
| `RunFlowTools` | `runFlow` | 调一条已编排流程（仅同步链；深度 1 防递归、30s 超时） | 否 |

🔴 `readFile`（read_file）那只**已回迁本模块**（2026-11-07 C′，`com.bidr.llm.document.FileMarkdownTool`，
分页语义仍复用本模块的 `PagedText`；langchain4j 随升级用 1.23，document 侧已零 lc4j 永留 JDK8）。
能力目录登记仍在 agent-console 的 `file-read` 包（字面量 `readFile`），
真名对账腿在本模块 `com/bidr/llm/document/FileMarkdownToolTest#工具注册名与登记件对账`（随迁 JUnit4 形态）。

不算数的两档：`FunctionalTool`（lambda→工具的机制件）；insight 的 smartquery 工具是智能问数**域级**
（在 core 仓但不是通用面）。业务只认自己句柄（fileId 等）的场景＝业务写薄壳解句柄再交给这些工具。

## yaml 配置项

| 键 | 默认值 | 说明 |
|---|---|---|
| `llm.streaming.idle-timeout-ms` | 15000 | 流式空闲收口超时（毫秒），已有内容但该时长无新 token 时按草稿收口 |
| `llm.streaming.max-wait-ms` | 3600000 | 流式生成硬超时（毫秒） |
| `llm.proxy.enable` | false | 大模型调用 HTTP 代理开关（约定键，由业务装配类读取） |
| `llm.proxy.host` | 空 | 代理主机 |
| `llm.proxy.port` | 0 | 代理端口 |
| `llm.stream-answer.key-prefix` | `llm:stream:answer:` | 流式回答存储的 Redis key 前缀 |
| `llm.stream-answer.ttl-seconds` | 600 | 运行中状态过期时间（秒） |
| `llm.stream-answer.finished-ttl-seconds` | 300 | 流结束后的短过期时间（秒） |
| `llm.stream-answer.min-write-interval-ms` | 300 | 中间态写入节流间隔（毫秒），0 表示不节流 |
| `llm.chat-sse.enabled` | true | 内置示例接口 `LlmChatDemoController` 的开关 |
| `llm.vision.base-url` | 空 | 多模态模型服务地址；留空回落默认模型地址 |
| `llm.vision.api-key` | 空 | 多模态模型密钥；留空回落默认模型密钥 |
| `llm.vision.model-name` | 空 | 多模态模型名（须支持图片输入，如 qwen-vl-max）；留空回落默认模型 |
| `llm.vision.timeout-seconds` | 180 | 多模态模型调用超时（秒） |
| `llm.agent.timeout-seconds` | 600 | Agent 长任务（维护问数/自主生成）LLM 调用超时（秒）；系统参数「Agent长任务超时(秒)」优先 |

`llm.proxy.*` 与框架全局 REST 代理（`my.rest.proxy.*`）相互独立，可单独为大模型调用开代理。

## 注意事项

- **线程池上下文**：在自定义线程池中异步调用模型时，`userIdSupplier`（如 `AccountContext::getUserId`）依赖 ThreadLocal，务必给线程池挂上 `com.bidr.authorization.config.async.ContextCopyingTaskDecorator`，否则工作线程取不到用户导致 Key 隔离失效。
- **配置签名要完整**：`getConfigSignatureWithoutKey` 漏掉字段会导致改了该字段但模型不重建；多拼无害，少拼有坑。
- **`generateContent` 会阻塞当前线程**直至生成完成/超时/取消，应在异步任务线程中调用，不要占用 Web 请求线程。
