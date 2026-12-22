# 本地开发排障速查

症状 → 先确认什么 → 常见原因 → 下一步。端口以契约为准：server `20000`、parser `20001`、web dev `20002`、管理 actuator `20003`（仅本机）。

## 服务起不来

| 症状 | 先确认 | 常见原因 | 处理 |
| --- | --- | --- | --- |
| `Connection refused` 访问 API | `curl -fsS http://127.0.0.1:20003/actuator/health` | Java 未启动或未加载 `.env` | 从 `kb-rag-deploy` source `.env` 后启动 jar；IDE 加 `spring.config.import=optional:file:.../.env[.properties]` |
| 健康检查非 UP | 日志中 MySQL/ES 连接错误 | 中间件未起或端口冲突 | `docker compose -f docker-compose.lite.yml ps`；`kb-rag-deploy/scripts/preflight.sh` |
| 启动报 `KB_CREDENTIAL_ENCRYPTION_KEY must …` | 该变量的值 | 不是 32 字节密钥的 Base64 | 用 `openssl rand -base64 32` 生成；库里已有密文时必须用原来的密钥 |
| server 与中间件不同机时连不上 | 中间件主机上的端口监听地址 | 中间件端口默认只绑定 `127.0.0.1` | 在中间件主机的 `.env` 设置 `KB_BIND_ADDRESS`，并用防火墙限制来源 |
| parser 健康失败 | `curl :20001/health` | venv 未建或端口占用 | `kb-rag-parser` 下创建 venv 并 `uvicorn app.main:app` |

## 索引一直不「已就绪」

1. 管理台文档详情看阶段与错误码。
2. 无 embedding Key 时向量会 `SKIPPED`，BM25 仍可用（见根 README）。
3. 解析失败：查 server 调 parser 的 HTTP 日志；单独对 parser 上传样例复现。
4. server 重启过：停在「处理中」的文档会自动续跑，默认要等 10 分钟没有进展才接手，日志搜 `interrupted index task resubmitted`。
   连续中断 3 次会标记失败，多半是这份文件拖垮了进程，先单独解析它再重试。
5. 上传失败的恢复：见 [`kb-rag-deploy/docs/DOCUMENT-UPLOAD-RECOVERY.md`](../kb-rag-deploy/docs/DOCUMENT-UPLOAD-RECOVERY.md)。

## 检索结果不对或变少

| 现象 | 常见原因 | 处理 |
| --- | --- | --- |
| `degraded` 含 `vector_route_unavailable` | 没配嵌入模型，或嵌入服务、向量引擎故障 | 配了 Key 仍出现时，查日志中的 `errorCode` |
| `degraded` 含 `bm25_route_unavailable` | Elasticsearch 故障 | 查 ES 状态；此时只有其余召回路在工作 |
| 恢复备份后 Qdrant 向量检索全部失败 | 集合恢复了，别名没有恢复 | 用当前版本的 `restore.sh` 重新恢复，它会重建别名 |
| 已发布应用仍返回修改前的内容 | 已发布版本固定返回发布时的正文，这是设计 | 重新发布；要立即停用某段内容，先禁用该分片 |
| 编辑分片后用旧 `chunk_id` 操作报错 | 分片被已发布版本引用时，编辑会产生新的 `chunk_id` | 使用接口返回的新 id |

## 检索有结果、问答失败

- 未配置 `CHAT_MODEL` / Key → 开放 `chat` 返回 `UPSTREAM_MODEL_ERROR`，`search` 仍可用。
- 员工 SSE 中断：[`CHAT-STREAM-LIFECYCLE.md`](../kb-rag-deploy/docs/CHAT-STREAM-LIFECYCLE.md)、[`CHAT-DIAGNOSTICS.md`](CHAT-DIAGNOSTICS.md)。

## 前端连不上后端

- Vite 代理目标是否与 server 端口一致（默认 `20000`）。
- 浏览器请求返回 403，而 `curl` 正常：检查 `.env` 是否有空值的 `CORS_ALLOWED_ORIGINS=`，它会拒绝所有浏览器来源，删掉该行即可。
- 会话：浏览器是否带 `satoken`；401 时先重新登录。
- `npm run build` 通过但 dev 白屏：看控制台与 `npm test` 是否已有失败用例。

## CI 本地复现

```bash
./scripts/dev-gate.sh              # 全模块（耗时）
./scripts/dev-gate.sh server web     # 只跑指定模块
```

单模块命令表见 [`CONTRIBUTING.md`](../CONTRIBUTING.md)。

## 仍无法定位

1. 对照 [`CODEBASE-MAP.md`](CODEBASE-MAP.md) 找到对应 `*Service` 与现有 `*Test`。
2. 在 `kb-rag-deploy/docs/` 搜功能关键词（契约文档通常写明边界与已知偏离）。
3. GitNexus：`query` / `context` 查调用链（见根目录 `AGENTS.md`）。