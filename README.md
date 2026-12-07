# SQL Agent（当前架构说明）

## 一、整体架构（你当前确认版）

```text
┌──────────────────────────────┐
│ Browser UI (index.html)      │
│ POST /api/query              │
└───────────────┬──────────────┘
                │
                ▼
┌─────────────────────────────────────────────┐
│ QueryController                             │
│ - 切 namespace/database 上下文              │
│ - 调 QueryOrchestrator.queryWithRetry       │
└───────────────┬─────────────────────────────┘
                │
                ▼
┌─────────────────────────────────────────────────────────────────────────────┐
│ QueryOrchestrator                                                          │
│ 1) namespace 专属 QueryEnhancer（每个业务自己做）                          │
│ 2) 拉取 schema/sample + SOP + question-sql memory                          │
│ 3) 路由决策 + 预算裁剪 + 组装 Prompt                                        │
│ 4) LLM 生成 SQL -> 清洗/校验 -> 执行 -> 最多重试3次                        │
└──────────────────────────────┬──────────────────────────────────────────────────────┘
                               │
                               ▼
             ┌─────────────────────────────────────────────────┐
             │ 并行输入源（由 Orchestrator 编排汇聚）           │
             └──────────────┬────────────────┬─────────────────┘
                            │                │
            ┌───────────────▼───────┐ ┌──────▼────────────────┐ ┌──────────────────────────▼───┐
            │ storage.metadata       │ │ retrieval.sop         │ │ storage.sqlmemory             │
            │ DatabaseMetadataService│ │ SopRetrievalService   │ │ QuestionSqlVectorStore        │
            │ 客户侧维护的固定元数据   │ │ SOP 文档混合检索        │ │ 历史 Question-SQL 稠密召回     │
            └────────────────────────┘ └───────────────────────┘ └──────────────────────────────┘
```


## 二、核心设计原则

1) namespace 自治增强
- 每个业务 namespace 拥有自己的增强器（QueryEnhancer）
- 不再使用 `SopRetrieverFactory` 这种按 retriever 分派的结构
- 增强层做“业务前置判断/信号补强”；SOP retriever 保持“纯召回”

2) 通用能力仅抽 util
- 真正可复用的共性（如时间解析）放 util
- 业务差异（时间格式、时间窗口、字段语义）放各自 namespace enhancer

3) 每个 namespace 自己的 PromptBuilder
- 每个 namespace 可以有独立 PromptBuilder
- 负责本业务 Prompt 片段组装、优先级控制、注入策略
- Orchestrator 只做流程编排，不写业务拼装细节


## 三、推荐包结构（目标）

- `org.sqlagent.retrieval.enhancer`
  - `NamespaceQueryEnhancer`（接口）
  - `DefaultNamespaceQueryEnhancer`
  - `SSISNamespaceEnhancer`
  - `FinanceQueryEnhancer`
  - ...

- `org.sqlagent.retrieval.util`
  - `TimeParseUtil`（时间解析/标准化工具）

- `org.sqlagent.retrieval.promptbuilder`
  - `NamespacePromptBuilder`（接口）
  - `DefaultPromptBuilder`
  - `SSISPromptBuilder`
  - `FinancePromptBuilder`
  - ...


## 四、配置

1) namespace -> database + DDL tables（JSON）
- 文件：`src/main/resources/config/namespace-ddl.json`
- `profiles.<namespace>.database`
- `profiles.<namespace>.tables`（最多 20 张，超出自动截断）

2) namespace 置信度权重（JSON）
- 同文件：`confidenceProfiles`
- 例如：
  - `jp`: sop 0.8 / ddl 0.1 / example 0.1
  - `finance`: sop 0.2 / ddl 0.4 / example 0.4


## 五、检索与注入（当前约束）

1) Metadata（schema + sample rows）
- schema 来自 `INFORMATION_SCHEMA.COLUMNS`
- sample rows：每表 `TOP 3`
- 过滤大字段：`varbinary/binary/image/text/ntext/xml`
- 内部追踪表 `PromptTraceFeedback` 不进入上下文
- DDL 受 namespace 表清单限制（最多20）

2) SOP（纯召回）
- 路径：`src/main/resources/rag/<namespace>/*.txt`
- `SopDocumentStore` 负责向量入库（`<namespace>_sop`）
- `DefaultSopRetriever` 做 hybrid（sparse + dense）打分与 topN 选择

3) Question-SQL 记忆
- 默认召回 2 条
- Qdrant 不可用时自动回退本地内存


## 六、请求链路（简版）

1. `QueryController` 收到 `database(namespace)` + `question`
2. `QueryOrchestrator` 调 namespace enhancer（可使用 `TimeParseUtil`）
3. 调 namespace PromptBuilder 生成本业务 Prompt 片段
4. 合并 SOP/DDL/example，按权重路由
5. 生成 SQL 并执行，写入 `PromptTraceFeedback`


## 七、接口

1) `POST /api/query`
请求体：
```json
{
  "question": "你的问题",
  "database": "ssis",
  "sessionId": "可选"
}
```

2) `POST /api/query/prompt-feedback`
请求体：
```json
{
  "traceId": "prompt trace id",
  "database": "ssis",
  "score": 4,
  "comment": "可选"
}
```


## 八、依赖与启动

1. `ollama serve`
2. `ollama pull nomic-embed-text`
3. `docker run -d --name qdrant -p 6333:6333 qdrant/qdrant`（可选，推荐）
4. `mvn spring-boot:run`
5. 打开 `http://localhost:8083`
