# kb-rag 企业场景回归评测套组（eval-suites）

本目录独立于 [`demo/`](../demo/README.md) 开箱即用演示集，提供面向企业真实业务场景的**多格式语料库 + 96 条全维度回归评测集 + 零依赖 CLI 批量导入脚本**，在不修改前后端源码的前提下，直接通过 `kb-rag-server` 现有接口完成建库、文档上传与 `batch-import` 批量导入。

## 一、语料总览（`enterprise-v1/docs/`）

以原创模拟企业「云帆智联（YunFan Cloud）」为背景，构建 **3 大企业高频知识库业务域 × 9 篇多格式文档**（`md` / `docx` / `pdf` / `xlsx`），全部由脚本字节级确定性生成（不含真实公司、个人隐私或版权素材）：

| 业务域 | 文档文件 | 格式 | 核心验证点 |
|---|---|---|---|
| 行政人事与财务（HR） | `docs/hr-01-leave-and-attendance.md` | Markdown | 弹性工时、迟到容错、补卡、法定/福利假期、加班调休、请假审批矩阵 |
| 行政人事与财务（HR） | `docs/hr-02-travel-and-reimbursement.docx` | Word | 多级标题解析；城市分级、事前审批、超标自付、餐补互斥、抬头税号与跨年截止 |
| 行政人事与财务（HR） | `docs/hr-03-expense-matrix.xlsx` | Excel（双 Sheet） | 职级×城市住宿/招待标准矩阵 + 通讯/体检/司龄/内推/认证/人体工学补贴 |
| 客户服务与售后（CS） | `docs/cs-01-refund-and-warranty.md` | Markdown | 7 天无理由与 5 类例外、30 天 DOA 绿色通道、退款时效、券/积分返还、发票冲红、脱保维修 |
| 客户服务与售后（CS） | `docs/cs-02-sla-and-escalation.docx` | Word | P1-P4 故障定义、L1-L3 升级时限、Service Credit 阶梯与免责条款、客户隐私边界 |
| 客户服务与售后（CS） | `docs/cs-03-membership-and-billing.xlsx` | Excel（双 Sheet） | 四档订阅月费/年付折扣/席位/QPS/SSO/日志留存 + 故障响应与升降级规则 |
| 技术运维与排障（Ops） | `docs/ops-01-api-gateway-runbook.md` | Markdown | `YF-4xxxx`/`5xxxx` 精确错误码表、HMAC-SHA256 签名防重放、令牌桶、熔断三态机、灰度回滚 SOP |
| 技术运维与排障（Ops） | `docs/ops-02-incident-architecture-guide.pdf` | PDF（含 2 张内嵌图） | 缓存三防、HikariCP 与慢 SQL、RPO/RTO 容灾 + **全链路高可用架构图** & **P1 应急泳道图** |
| 技术运维与排障（Ops） | `docs/ops-03-deployment-and-alerts.pdf` | PDF（含 1 张内嵌图） | 上线三项质量门禁、P1-P3 告警静默、日志热冷/审计留存 + **金丝雀灰度自动回滚图** |

## 二、评测集矩阵（`enterprise-v1/datasets/`，共 96 条）

三大业务域严格均衡（HR 32 / CS 32 / Ops 32），全部 96 条均配有高质量 `expected_answer`，可同时运行**普通检索评测**与**最终答案质量评测（LLM-as-Judge）**：

| 套件 ID | 评测集名称 | 用例数 | 覆盖维度与指标意义 |
|---|---|---:|---|
| `01-single-turn-retrieval` | 企业回归-01-基础检索与精准定位 | 32 | 单轮 SPAN 锚定；精确错误码/税号（验证 BM25）、口语同义改写（验证向量）、规则边界 |
| `02-multiturn-and-crossdoc` | 企业回归-02-多轮对话与跨文档综合 | 24 | **14 条多轮对话改写**（覆盖 `multi_turn` 指标组）+ **10 条跨文档/跨业务域多证据用例**（验证 Recall@K 全证据召回） |
| `03-multimodal-and-table` | 企业回归-03-图表理解与表格推理 | 16 | **6 条 DOCUMENT 锚定**（含 3 张 PDF 内嵌架构/流程图 VLM 图文解析 + 3 条制度综述）+ **10 条 Excel 表格多条件定位** |
| `04-refusal-and-final-answer` | 企业回归-04-防幻觉拒答与终答评分 | 24 | **16 条无依据拒答**（`expected_refusal: true`, `evidences: []`，覆盖域外/缺失细节/虚构实体/诱导越界）+ **8 条规则推理与数值计算高难终答** |

## 三、快速导入指南

### 1. 获取会话令牌（`satoken`）

`kb-rag-server` 管理接口使用自定义请求头 `satoken` 鉴权（见 `application.yml` 中 `sa-token.token-name: satoken`）。登录管理控制台后，在浏览器开发者工具（Network 面板）任意 `/api/v1/...` 请求头中复制 `satoken` 值。

### 2. 本地干跑演练（无需启动服务）

```bash
python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/import_eval_suite.py --dry-run
```

### 3. 一键建库、上传文档并导入全部 4 套评测集（共 96 条）

```bash
export KB_RAG_TOKEN="<你的 satoken>"

python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/import_eval_suite.py \
  --base-url http://127.0.0.1:20000
```

脚本默认具备幂等能力：
- 若同名知识库已存在，直接复用；
- 若同名文档已存在，不重复上传；
- 自动轮询等待全部 9 篇文档进入 `INDEXED` 状态，确保 `current_version_id` 就绪后再导入用例；
- 若同名评测集已存在，自动跳过（如需新建副本可加 `--allow-duplicate-name`）。

### 4. 常用进阶用法

```bash
# 仅导入指定套件（例如多轮 + 防幻觉拒答）
python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/import_eval_suite.py \
  --base-url http://127.0.0.1:20000 \
  --token "$KB_RAG_TOKEN" \
  --suites 02-multiturn-and-crossdoc,04-refusal-and-final-answer

# 将 4 套 96 条合并导入为单个全量回归评测集
python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/import_eval_suite.py \
  --base-url http://127.0.0.1:20000 \
  --token "$KB_RAG_TOKEN" \
  --merge-dataset "企业全量回归评测集（96条）"

# 导入到已有知识库，并把转换后的 batch-import JSON 载荷留档到本地目录
python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/import_eval_suite.py \
  --base-url http://127.0.0.1:20000 \
  --token "$KB_RAG_TOKEN" \
  --kb-id kb_xxxxxxxx \
  --export-batch-dir /Volumes/fyoung/tmp/kb-rag-batch-payloads
```

## 四、维护与离线校验

```bash
# 1. 重新确定性生成 docx / xlsx / pdf（正文未改时字节与 SHA-256 完全不变）
python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/generate_enterprise_docs.py

# 2. 离线全量校验（SHA-256 + 字段契约 + NFKC 去空白精确子串匹配）
python3 kb-rag-deploy/eval-suites/enterprise-v1/tools/verify_eval_suites.py

# 3. 运行单元测试（含 Mock Server 完整导入、幂等与异常分支验证）
python3 -m unittest discover -s kb-rag-deploy/eval-suites/enterprise-v1/tools -p "test_*.py" -v
```
