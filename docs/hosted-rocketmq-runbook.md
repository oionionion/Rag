# DocMind：RocketMQ + 托管 HTTP 模型运行手册

这是一个**显式选择**的运行方式，不是对开发库的一键迁移。旧启动器仍用 Kafka。新路径使用 RocketMQ 普通消息＋MySQL Outbox，不使用 RocketMQ 半消息；原件仍在 MinIO，ES 存可引用的分块原文而非 PDF 二进制。无需本机 GPU，不安装任何模型权重。下方脚本不要填入真实密钥提交到 Git。

## 启动前确认

1. 保留 MySQL、Redis、MinIO 和安装了对应版本 IK 的 ES。普通使用需要可达的 RocketMQ NameServer **以及 Broker 广播地址**，在 Broker 上预建普通主题 `DocMindFileTasks`；用独立消费组 `DocMindFileWorkers`。不要为了方便将无认证的开发 Broker 暴露到公网。隔离验收脚本会自建一次性主题和 Broker，不是部署脚本。
2. 暂停新增入库和重建，排空 Kafka 原消费组，核对 `SENT` 但文件未完成、消费中、重试和死信；不能只数 `PENDING`。停止旧 worker 后才启动相同工作负载的 RocketMQ worker。回切也要排空 RocketMQ，包括 retry topic、DLQ 和库内死信。不要把历史积压两边同时重放。
3. 如果要从 IDE 启动，激活 `dev,hosted-rocketmq`（新 profile 最后）。命令行可在 JDK 17 环境运行 `mvn -DskipTests package`，再运行 `java -jar target/docmind-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev,hosted-rocketmq`。已有 JAR 不会因为源码改动自动更新。不要同时运行旧启动器里的后端。这里验证的是非生产环境；原有 `prod` 校验器另行要求 legacy provider 配置，不能直接宣称 `prod,hosted-rocketmq` 可替代生产部署，也不要为通过校验填入真实公网密钥。
4. 填的是**服务 API**，不是浏览器聊天页。每个模型配置单独端点、服务商实际暴露的模型 ID、独立密钥；使用获准传输资料的 HTTPS 服务。网页可试用不代表 API 免费或支持对应协议。默认不启动内置知识文档导入，不启用回答模型故障外发回退。先用合成资料；外部服务需要另外授权。

| 作用 | 环境键（不要把密钥写进文档） | 协议、选择和边界 |
|---|---|---|
| 队列 | `DOCMIND_ROCKETMQ_NAMESERVER`、`DOCMIND_ROCKETMQ_TOPIC`、`DOCMIND_ROCKETMQ_GROUP` | Outbox ID 是一次业务投递的稳定键，不是按 MD5 做全局 exactly-once。|
| PDF | `DOCMIND_OCR_URL`、`DOCMIND_OCR_MODEL`、`DOCMIND_OCR_API_KEY`、`DOCMIND_OCR_MAX_PAGES` | 选择 **PaddleOCR-VL-1.5**；完整 `/chat/completions` 地址，兼容 base64 PNG、`OCR:` 和 `Table Recognition:`。网关须返回 `choices[0].message.content` 文本。普通可读 PDF 用 PDFBox 直接提取。不是 Paddle 多模型 pipeline 或任意网站的布局 API。|
| 向量 | `DOCMIND_EMBEDDING_URL`、`DOCMIND_EMBEDDING_MODEL`、`DOCMIND_EMBEDDING_API_KEY`、`DOCMIND_EMBEDDING_DIMENSION` | 候选 **BAAI/bge-m3，原生 1024 维**。兼容 `/embeddings`，必须支持文本数组，结果个数、下标和向量长度必须匹配。不把项目原先的 2048 视为质量结论，也不手动截断或补零。按 float32 裸向量每块 4 KiB 对 8 KiB；这不是整个 ES 索引大小或速度测量。|
| 重排 | `DOCMIND_RERANK_ENABLED`、`DOCMIND_RERANK_PROTOCOL=flat`、`DOCMIND_RERANK_URL`、`DOCMIND_RERANK_MODEL`、`DOCMIND_RERANK_API_KEY` | 候选 **BAAI/bge-reranker-v2-m3**，完整 rerank 端点，接收 `query/documents/model/top_n`，从 `results[].index/relevance_score` 取结果。重排默认关，不能把缺少重排当作召回失败，更不能说已验证它提升了多少。|
| 回答 | `DOCMIND_CHAT_URL`、`DOCMIND_CHAT_MODEL`、`DOCMIND_CHAT_API_KEY` | 选服务可提供的 **Qwen3-14B** 一档做基线，不是越大越好；OpenAI 兼容 chat completions。普通问答要验证 SSE 流和引用；Agent 还需要验证增量 `tool_calls` 和 tool 结果续答。非思考模式须由服务端/模型模板配置支持；这里不承诺每个托管站点支持。|

**切换向量空间不是改一个数字。** 现有库中，profile 只新增 `hosted` 目标，保留当前活动向量空间；未获准的旧服务不会收到请求。管理员 `POST /api/v1/admin/knowledge-index/rebuild`，请求体 `{"targetProvider":"hosted","fresh":false}`，查看同路径 `GET`，确认新索引数量、抽样查询和别名，再开放流量。重建会调用模型，须取得授权、考虑计费；未切换不要继续放上传任务。旧系统/旧向量空间要一起回滚，而不只是把 profile 关掉。若现有 ES 只有无版本元数据的物理索引，不能将其当作已验证的新空间使用。

**空白实例**（新的 MySQL 和 ES，绝非存量库）：若沿用默认 `aliyun` 这一历史 provider 编码作为初始活动槽，将 `EMBEDDING_API_URL / EMBEDDING_API_MODEL / EMBEDDING_DIMENSION` 也显式设成与 `DOCMIND_EMBEDDING_URL / DOCMIND_EMBEDDING_MODEL / DOCMIND_EMBEDDING_DIMENSION` 相同。实际请求只用专用托管 key。初始化后核对 ES mapping `_meta.modelVersion`、`vector.dims` 和活动槽；槽名不是模型供应商证明。不可用此法改写旧索引。

## 无模型费用的验收

WSL 非 root 用户在**只有回环接口**的 netns 中，从仓库根运行（`TOOLS` 是本机工具父目录，`ROCKET_HOME` 是解压的 Apache RocketMQ 5.3.3 二进制，`TMP` 是 E 盘的测试目录，Maven 缓存中需已有依赖）。启动命名空间、开启 lo 后应降权到工作用户，再执行：

```sh
python3 scripts/smoke_hosted_stack.py --tools "$TOOLS" --tmp "$TMP" --rocket-home "$ROCKET_HOME" -- \
  "$TOOLS/maven/bin/mvn" -o -Dmaven.repo.local="$MAVEN_CACHE" \
  -Dtest=HostedRocketIngestionIT,RocketFileTransportTest,HostedPdfLayoutTest,HostedModelHttpTest,HostedProviderRoutingTest test
```

该脚本只使用独立临时存储，新建测试数据库和索引。合成 TXT/PDF 从 HTTP 分片上传与合并进入 MySQL Outbox、真实 RocketMQ、MinIO、解析、Embedding HTTP、ES，最后核查 MySQL 状态和能搜回的原文。**Embedding 是本机 HTTP 测试替身，扫描页与模型路由是单独的协议测试；这不验证真实模型质量、供应商计费、真实前端页面或线上恢复 SLA。** Broker 测试另外注入首次业务处理失败，检查重投和位点。进程退出时服务停止，测试数据和日志留在指定临时目录（可占用 GB）；不要套用生产的数据目录。

## 特殊文档不要说过头

- 有可选文字不等于有正文：页眉＋扫描正文可分离时，保留原生页眉，OCR 正文，只索引一份。双栏仅在能确认栏间空白时调整顺序。
- 对规则有线表保留行列，并把首行上下文带进每个可检索数据行；无法证明是表头时称“首行”。扫描表须核对模型输出与可见网格的行列数。引用粒度是**原始物理页**，不是已经实现了单元格高亮。
- 复杂合并单元格、多级表头、无线表、跨页续表不能保证恢复；不把上一页标题凭空套到下一页。遇到不能判定的结构宁可报告该页需复核。普通 Office 等非 PDF 保留 Tika：它覆盖格式、提供正文，不保证 Excel 公式与表格语义，也不能用抽取字数证明质量。
- **首要风险：**同一原件被不同身份上传时，目前清理/ES ID 仍按文件哈希，权限元数据可能互相覆盖。应先用两个组织上传同一合成私有文件，分别查询并重试其中一份，核查可见性与 ES 文档归属。队列替换没有修复这个边界。其次才是长 OCR 跨过租约超时后旧、新 worker 同时做外部副作用。
## 一分钟口述（可以直接用，别说成线上吞吐基准）

> 我把“上传受理”和“可以检索”分开。合并成功后，MySQL 在一个事务里写文件待处理和 Outbox；投递器收到 RocketMQ 的 SEND_OK 才标 SENT。这里刻意没用事务消息：我们要在 Broker 离线时依然能受理，而半消息的第一跳就需要 Broker。消费端先用数据库条件更新认领，能认领才读 MinIO、解析和按批向量化；ES 写成功后再由当前租约持有人标完成。线程池只是执行器，进程退出就丢内存中的任务；单 MySQL 任务表加 worker 也完全可做，是组件更少的替代方案。我选 MQ 是为了展示可分离的消费、重试与死信，并不是证明数据库扛不住。这里保证的是可恢复、可重复交付，不是 OCR 或模型费用只发生一次。

| 故障推演 | 哪条证据区分正确答案 |
|---|---|
| ① Broker 停了，合并请求却成功；要不要重新上传？ | 看 MySQL 的文件向量状态和 Outbox。两者已经提交时状态为等待，dispatcher 退避补发，原件仍在 MinIO。`SENT` 只证明投递，不代表可检索。若 Broker 收到而 `SENT` 未落库，会补发同一 Outbox ID。|
| ② ES 已收到第一批，worker 进程被杀。谁收拾残局？ | 找 MySQL `processingStartedAt`、`heartbeatAt` 和 conditional update；redelivery 在活租约存在时能跳过，真正无人工作的旧认领由恢复作业在心跳过期后重排。重做不是从上一批续传，而是清旧分块和索引、重新解析/Embedding/写 ES；用户可能先看到处理中，或短时只有部分片段。达到恢复上限则失败，并非最终必成功。|
| ③ 相同消息在完成标志落库后又到达，还会再扣一次模型费用吗？ | 正常首次上传任务已 `COMPLETED` 则不再认领，无须再次调用模型；如果第一次是在模型成功后、完成标志前退出，答案相反。稳定 ES 文档 ID 避免条数翻倍，不能撤销已完成的 HTTP 调用；显式 REINDEX 也不是重复的首次上传。|

开源对照用 **Apache RocketMQ 自身**：官方 `rocketmq-example` 的 `TransactionProducer` / `TransactionListenerImpl` 演示半消息与回查；样例的内存事务状态不是本项目可直接使用的恢复依据。官方客户端 `ConsumeMessageConcurrentlyService` 的处理成功、稍后重试和更新消费进度，也解释了为何测到回调不等于 Broker 上的位点已推进。特殊 PDF 的“表头错列”“跨页拼行”等是适合现场推演的题型，不是本项目已测出的真实模型准确率。
