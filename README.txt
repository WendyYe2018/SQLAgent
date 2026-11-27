SQL Agent（精简版）说明

一、当前保留的核心架构（已删除推荐问题等无关逻辑）

┌──────────────────────────────────────────────────────────────────┐
│                        Browser UI (index.html)                  │
│      输入 question + database，调用 POST /api/query             │
└───────────────────────────────┬──────────────────────────────────┘
                                │
                                ▼
┌──────────────────────────────────────────────────────────────────┐
│ QueryController                                                  │
│ 1) 切换当前数据库上下文                                          │
│ 2) 调用 QueryOrchestrator.queryWithRetry                        │
│ 3) 返回 SQL / 数据 / 回答 / 澄清信息                            │
└───────────────────────────────┬──────────────────────────────────┘
                                │
                                ▼
┌──────────────────────────────────────────────────────────────────┐
│ QueryOrchestrator（编排核心）                                   │
│ 1) PromptContextAssembler 组装上下文（DDL + memory + SOP）       │
│ 2) LlmGateway 调模型生成 SQL                                    │
│ 3) SqlValidator 校验只读安全                                    │
│ 4) SqlExecutor 执行 SQL                                         │
│ 5) QuestionSqlMemoryService 记录 question-sql（仅最终成功 SQL） │
│ 6) 失败重试 + 中间SQL探测（intermediate_sql）                   │
└───────────────┬───────────────────────┬──────────────────────────┬──────────────┘
                │                       │                          │
                ▼                       ▼                          ▼
┌──────────────────────────────┐   ┌──────────────────────────┐   ┌──────────────────────────────────┐
│ storage.metadata             │   │ retrieval.sop            │   │ storage.sqlmemory                │
│ DatabaseMetadataService + DB │   │ SopRetrievalService      │   │ QuestionSqlVectorStore + Qdrant │
│ 读取 SQLServer DDL/sample    │   │ 召回匹配 SOP 并注入 Prompt │   │ 存储/读取正确 question-sql 记忆  │
└──────────────────────────────┘   └──────────────────────────┘   └──────────────────────────────────┘

二、代码目录分层（按 storage / retrieval 拆分）

- `application/query/QueryOrchestrator`：查询主流程编排
- `storage/metadata/DatabaseMetadataService`：SQL Server 元数据存储访问（DDL/sample）
- `storage/sqlmemory/QuestionSqlVectorStore`：正确 SQL 记忆存储（Qdrant + 本地降级）
- `storage/sop/SopDocumentStore`：按 database 加载 SOP 文档
- `retrieval/sop/SopRetrievalService`：SOP 相关性召回（topN）
- `retrieval/sqlmemory/QuestionSqlMemoryService`：历史 question-sql 召回与写入入口
- `retrieval/prompt/PromptContextAssembler`：拼接 DDL/sample/memory/SOP 上下文
- `retrieval/prompt/PromptTemplateService`：加载 Prompt 模板
- `db/`：`DatabaseContextHolder`、`SqlExecutor`、`SqlValidator`、`SqlCleaner`
- `service/`：`LlmGateway`、`OllamaLlmGateway`

三、启动步骤

1. 启动 Ollama
   ollama serve

2. 下载 embedding 模型
   ollama pull nomic-embed-text

3. 启动 Qdrant（可选但推荐；不用也可运行，记忆将降级）
   docker run -d --name qdrant -p 6333:6333 qdrant/qdrant

4. 启动项目
   mvn spring-boot:run

5. 访问
   http://localhost:8083


四、接口

- POST /api/query
  请求体：
  {
    "question": "你的问题",
    "database": "taobao"
  }

五、客户 SOP 文档接入方式

- 目录规范：
  - `src/main/resources/rag/taobao/*.txt`
  - `src/main/resources/rag/ssis/*.txt`
- 行为：
  - 系统按当前 `database` 扫描对应目录下 `.txt`；
  - 先按 `question` 关键词相关性召回，再只注入 top 1~3 份 SOP（不是全量灌入）；
  - 作为 `SOP Context` 注入 SQL 生成提示词；
  - 超长内容会被 token 预算自动裁剪。


六、依赖检查（Qdrant 连通性）

- 查看容器：
  docker ps --filter "name=qdrant"
- 查看端口：
  docker port qdrant
- 探活：
  curl.exe http://localhost:6333/collections

如果返回 Connection refused，表示 Qdrant 未启动或端口未监听。

七、学习用日志（召回 / Prompt / 记忆）

- 日志文件：`logs/sql-agent.log`
- 日志级别（默认）：
  - `root: INFO`
  - `org.sqlagent: DEBUG`
- 说明：日志里对长文本做了预览截断（`...(truncated)`），避免刷屏。

已覆盖的关键日志链路：

- `QueryOrchestrator`
  - 每次重试轮次（attempt）
  - 是否触发 `intermediate_sql`
  - 最终 SQL 候选与执行行数
  - Prompt 组装后各区块长度（schema/sample/examples/sop/final）
  - Prompt 各区块预览（DEBUG）

- `retrieval.sqlmemory.QuestionSqlMemoryService`
  - question-sql 召回数量
  - 写入 question-sql 记忆（仅最终成功 SQL）

- `storage.sqlmemory.QuestionSqlVectorStore`
  - 向量召回起始信息（collection / limit / question）
  - Qdrant 命中数、异常降级到本地召回
  - embedding 向量维度（DEBUG）
  - 记忆写入本地 / Qdrant 状态

- `retrieval.sop.SopRetrievalService`
  - SOP 文件扫描数量
  - 命中文件与 score
  - 最终注入 SOP 上下文长度

- `retrieval.prompt.PromptContextAssembler`
  - schema / sample 提取结果
  - token budget 裁剪分配与裁剪后长度

你可以在发起一次 `/api/query` 后，按以下关键词 grep 日志观察完整链路：

- `开始 Question-SQL 召回`
- `开始 SOP 召回`
- `Prompt 预算裁剪`
- `Prompt 组装完成`
- `最终 SQL 候选`
- `最终 SQL 执行成功`
