SQL Agent（当前实现说明）

一、整体架构图

┌──────────────────────────────┐
│ Browser UI (index.html)      │
│ POST /api/query              │
└───────────────┬──────────────┘
                │
                ▼
┌─────────────────────────────────────────────┐
│ QueryController                             │
│ - 切 database 上下文                        │
│ - 调 QueryOrchestrator.queryWithRetry       │
└───────────────┬─────────────────────────────┘
                │
                ▼
┌──────────────────────────────────────────────────────────────────────────┐
│ QueryOrchestrator                                                       │
│ 1. 拉取 schema/sample + SOP + question-sql memory                       │
│ 2. 路由决策 + 预算裁剪 + 组装 Prompt                              │
│ 3. LLM 生成 SQL -> 清洗/校验 -> 执行 -> 最多重试3次                      │
│ 4. 落 PromptTraceFeedback + 返回 promptTraceId                           │
└─────────┬─────────────────────────────┬──────────────────────┬──────────┘
          │                             │                      │
          ▼                             ▼                      ▼
┌──────────────────────────┐  ┌──────────────────────────┐  ┌────────────────────────────┐
│ storage.metadata         │  │ retrieval.sop            │  │ storage.sqlmemory          │
│ DatabaseMetadataService  │  │ SopRetrievalService      │  │ QuestionSqlVectorStore     │
│ schema + sample rows     │  │ SOP 召回 + 置信度         │  │ Qdrant + 本地降级记忆       │
└──────────────────────────┘  └──────────────────────────┘  └────────────────────────────┘


二、召回与注入规则（重点）

1) Metadata（schema + sample rows）

- schema 来自 `INFORMATION_SCHEMA.COLUMNS`
- sample rows：每表 `TOP 3`
- 过滤大字段类型：`varbinary/binary/image/text/ntext/xml`
- 行长度过长会截断
- **内部追踪表不参与上下文**：`PromptTraceFeedback`（不会再进入 schema/sample）
- metadataScore：
  - 无 schema：`0.0`
  - 有 schema 且有 sample：`0.8`
  - 有 schema 无 sample：`0.55`

2) SOP 召回（retrieval.sop）

- 路径：`src/main/resources/rag/<database>/*.txt`
- 打分：
  - question token 命中文件名 `+3`
  - question token 命中文本 `+1`
  - 错误码 token 命中文件名 `+8`
  - 错误码 token 命中文本 `+5`
- 按分排序后仅注入 topN（最多 3 份）
- confidence：基于 `topScore/12` + top/second 分差增益（上限 1.0）
- 命中文件名写入 `sop_file_names`

3) Question-SQL 历史记忆（retrieval.sqlmemory + storage.sqlmemory）

- 默认召回 2 条
- 先走 Qdrant，失败自动降级本地内存
- memoryConfidence（按召回条数）：
  - 0条=0.0，1条=0.55，2条=0.72，3条及以上=0.82


三、路由图（1→3→2）

                ┌─────────────────────┐
                │ sopScore >= 0.65 ?  │
                └───────┬─────────────┘
                        │Yes
                        ▼
              ┌───────────────────────┐
              │ SOP_FIRST             │
              │ useMemoryExamples=No  │
              └───────────────────────┘
                        │No
                        ▼
          ┌──────────────────────────────┐
          │ metadataScore >= 0.50 ?      │
          └────────────┬─────────────────┘
                       │Yes
                       ▼
          ┌──────────────────────────────────────────┐
          │ METADATA_FIRST                           │
          │ useMemoryExamples = (memoryScore >= 0.60)│
          └──────────────────────────────────────────┘
                       │No
                       ▼
          ┌──────────────────────────────────────────┐
          │ MEMORY_FALLBACK                          │
          │ useMemoryExamples = (memoryScore > 0)    │
          └──────────────────────────────────────────┘

Prompt 预算比例：
- SOP_FIRST：schema 30% / sample 15% / examples 10% / sop 45%
- METADATA_FIRST：schema 45% / sample 25% / examples 10% / sop 20%
- MEMORY_FALLBACK：schema 40% / sample 20% / examples 30% / sop 10%


四、接口

1) `POST /api/query`

请求体：
{
  "question": "你的问题",
  "database": "ssis"
}

返回关键字段：
- `status`: `success | needs_clarification | error`
- `sql`
- `data`
- `answer`
- `promptTraceId`

2) `POST /api/query/prompt-feedback`

请求体：
{
  "traceId": "prompt trace id",
  "database": "ssis",
  "score": 4,
  "comment": "可选"
}

行为：
- 更新 `PromptTraceFeedback.customer_score/customer_comment/rated_at`
- `score >= 4` 时，把该 trace 对应 `question + generated_sql` 写入历史 question-sql 记忆库


五、Prompt Trace 表（SQL Server）

表名：`dbo.PromptTraceFeedback`

核心字段：
- `id`（自增主键）
- `trace_id`（唯一业务ID）
- `question`
- `database_name`
- `sop_score / metadata_score / memory_score`
- `route`
- `use_memory_examples`
- `sop_file_names`
- `prompt_content`
- `generated_sql`
- `execution_status`
- `error_message`
- `customer_score / customer_comment / rated_at`
- `created_at`


六、依赖与启动

1. `ollama serve`
2. `ollama pull nomic-embed-text`
3. `docker run -d --name qdrant -p 6333:6333 qdrant/qdrant`（可选，推荐）
4. `mvn spring-boot:run`
5. 打开 `http://localhost:8083`

Qdrant 探活：
- `docker ps --filter "name=qdrant"`
- `docker port qdrant`
- `curl.exe http://localhost:6333/collections`


七、关键日志（学习链路）

日志文件：`logs/sql-agent.log`

建议 grep：
- `开始 SOP 召回`
- `开始 Question-SQL 召回`
- `Prompt 路由决策`
- `Prompt 原始上下文`
- `Prompt 预算裁剪`
- `Prompt 组装完成`
- `最终 SQL 候选`
- `最终 SQL 执行成功`
