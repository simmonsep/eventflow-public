# EventFlow

**EventFlow 是一个自托管的 Webhook 路由与投递工作台，带重试、回放和可追溯的事件时间线。**

外部系统用签名 Webhook 把事件推进来，EventFlow 校验签名、幂等接收、按规则路由到目标、可靠投递，并把每一步记录成一条可查的时间线。投递失败可以重试，误操作可以回放，每一次判断都有证据。

![EventFlow 工作台：桌面视口下预览规则目标并查看签名事件的投递状态与时间线](assets/readme/workbench-desktop.gif)

- **[快速开始](#快速开始)** — 三个命令跑起来，发一条签名事件，看到投递记录
- **[它能做什么](#它能做什么)** — 已验收的能力边界
- **[投递链路](#投递链路)** — `Webhook → PostgreSQL + Outbox → Kafka → Router → Delivery Worker → HTTP targets`
- **[性能](#性能)** — 一次调度改动带来的 33 倍尾延迟差异，以及怎么复现
- **[桌面 / 平板 / 手机](#桌面--平板--手机)** — 同一个工作台的三种视口
- **[测试](#测试)** — 单元、集成与浏览器测试
- **[许可](#许可)**

---

## 它能做什么

以下每一项都已经在公开快照上跑通并留有记录，未列出的能力不在本版本范围内。

**签名 Webhook 接入**
两种方言：`GENERIC`（`X-EventFlow-Signature: t=<unix秒>,v1=<hex>`，签名素材是 `时间戳 + "." + 原始字节`）与 `GITHUB`（`X-Hub-Signature-256`）。签名密钥加密存放。时间戳超出容差窗口会被拒绝。

**幂等接入**
每个事件都必须带幂等键。相同键重复提交不会产生第二条事件，也不会产生第二次投递——键的比较在数据库里做，不依赖应用进程的内存。

**规则预览与一对多路由**
规则按优先级匹配事件类型，命中多条规则就会投递给多个目标，但同一个目标只会收到一次投递。在保存规则之前，可以先问"这条规则会把事件送到哪去"：预览走的是**已保存且已启用**的规则，与真实路由用同一套匹配器，因此预览结果和真实决策可以对得上。

**可靠投递**
目标投递带租约与重试。投递失败会按退避重试，达到上限后进入终态；终态失败可以在工作台里手动重试，重试保留同一个投递 ID。

**重试与回放**
回放是显式操作：确认一次就创建一个批次，为每个启用中的目标产生**新的**投递，已有的投递不受影响。回放批次带幂等键，同一次确认意图重复提交只会创建一个批次。

**响应式工作台**
同一套界面适配桌面、平板与手机，窄屏下事件列表改为卡片式。

**基于证据的离线诊断**
诊断是异步、只读的报告，它引用数据库里的具体行，每条结论都带可解析的引用。本版本默认的诊断模型是 `offline-rule-v1`，完全离线，**不调用任何在线大模型**。

**只读 MCP**
`POST /mcp` 暴露 JSON-RPC over Streamable HTTP，可调用的工具只有五个：`get_event`、`list_delivery_attempts`、`aggregate_failures`、`get_metrics`、`get_diagnosis`。**没有任何写工具**——回放、重试和配置都是有人在场的工作台动作。

---

## 快速开始

### 依赖

| 依赖 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 21 | 构建与运行 |
| Node.js | 22 | 只在构建工作台时需要 |
| Docker | 带 Compose v2 | 运行 PostgreSQL、Redis、Kafka 与应用 |
| Python | 3.10+ | 冒烟脚本与压测脚本 |

### 启动

工作台的静态资源由 `workbench` 构建进 Spring Boot 的静态目录，所以**先构建 UI，再打包 JAR**，顺序不能颠倒。

```bash
git clone https://github.com/simmonsep/eventflow-public.git
cd eventflow-public

# 1. 配置：复制模板并填入自己的值
cp .env.example .env
#    至少要改 EVENTFLOW_SECRET_KEY 和 EVENTFLOW_ADMIN_PASSWORD
#    生成方式：openssl rand -hex 32

# 2. 构建 UI 到静态资源，再打出 JAR
npm --prefix workbench ci
npm --prefix workbench run build
./mvnw -B -DskipTests package

# 3. 启动完整栈（应用在 127.0.0.1:3180）
docker compose --profile app up -d
```

等应用健康（`curl -fsS http://127.0.0.1:3180/actuator/health`），然后打开 **<http://127.0.0.1:3180>**，用 `.env` 里的 `EVENTFLOW_ADMIN_PASSWORD` 登录。UI 和 API 是同一个进程、同一个端口。

只有应用发布端口，且只绑回环地址；PostgreSQL、Redis、Kafka 只在 Compose 网络内可达。

### 发一条已签名的测试事件

先在界面里创建一个来源（Configuration → Sources），它会给出签名密钥；再创建一个目标和一个规则，把事件类型指向该目标。

> **密钥只在创建时显示一次。** 来源列表只显示"是否已配置密钥"，不再回显密钥本身。如果没记下来，只能新建一个来源——这是刻意的：密钥不进日志，也不再能从界面读回。

然后用同样的密钥签一条事件：

```bash
SOURCE=demo-orders
SECRET=<来源的签名密钥>
BODY='{"orderId":"SO-2026-0001","amount":128.5,"currency":"CNY","channel":"app"}'
TS=$(date +%s)
SIG=$(printf '%s.%s' "$TS" "$BODY" \
      | openssl dgst -sha256 -hmac "$SECRET" -hex | sed 's/^.* //')

curl -i -X POST "http://127.0.0.1:3180/api/v1/ingest/$SOURCE" \
  -H "Content-Type: application/json" \
  -H "X-EventFlow-Signature: t=$TS,v1=$SIG" \
  -H "X-EventFlow-Idempotency-Key: demo-key-1" \
  -H "X-EventFlow-Event-Type: order.created.v1" \
  -d "$BODY"
```

回答 `202 Accepted` 表示事件与它的 Outbox 记录已经落库，投递随后发生。

### 找到投递记录

在界面里：**Events** → 点开这条事件。详情页按时间线分三段：

1. **Ingress** — 来源、适配器、接收时间、载荷摘要（只给字段路径和类型，**不回显业务值**）
2. **Routing** — 每条命中的规则、目标、实际使用的 URL、命中原因、对应投递的状态
3. **Deliveries** — 每个目标一行：状态、尝试次数、下次重试时间、HTTP 状态码；展开可见每次尝试的记录

事件 id 也能直接查：

```bash
TOKEN=$(curl -s -X POST http://127.0.0.1:3180/api/auth/login \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$EVENTFLOW_ADMIN_PASSWORD\"}" \
  | python -c 'import json,sys; print(json.load(sys.stdin)["token"])')

curl -s -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:3180/api/events/<事件ID>" | python -m json.tool
```

### 一条命令的冒烟

仓库里有一个端到端冒烟脚本，只用公开 HTTP 面：登录、建来源、签一条事件、再读回来，并且验证一个坏签名确实被拒绝。

```bash
EVENTFLOW_ADMIN_PASSWORD=<你的密码> python3 scripts/dev/ci-smoke.py
```

`scripts/demo/demo.sh` 走得更远：投递失败产生重试与终态失败、把目标救回来后重试成功且投递 ID 不变、回放产生第二次投递而不动第一次、诊断结论逐条带可解析引用。

---

## 投递链路

```
Webhook → PostgreSQL + Outbox → Kafka → Router → Delivery Worker → HTTP targets
```

| 环节 | 做什么 | 关键性质 |
| --- | --- | --- |
| **Webhook** | 校验 HMAC 签名、时间戳窗口、幂等键 | 同一幂等键只入库一次 |
| **PostgreSQL + Outbox** | 事件与 Outbox 记录在**同一个事务**里落库 | 不会出现"收了事件但没有待投记录" |
| **Kafka** | Relay 把 Outbox 记录发布到主题 | 发布语义为持久化；Relay 失败不会丢事件 |
| **Router** | 按优先级匹配规则，决定投给谁 | 一次决策写入，事后可解释 |
| **Delivery Worker** | 领租约、发起 HTTP、记录尝试、按退避重试 | **外部至少一次**语义：可能重复，不会漏 |

两条语义要分开说：

- **接入侧是恰好一次**：幂等键在数据库层比较，重复提交返回同一条事件。
- **投递侧是至少一次**：Worker 领到租约后崩溃，目标可能已经收到请求而本地记录还没写上，所以目标必须能容忍重复。EventFlow 用 `X-EventFlow-Delivery-Id` 头把投递 ID 交给目标，去重由目标自己做。

租约机制让"谁在处理这条投递"是明确的：Worker 领取时写入租约，过期后其他 Worker 才能接手。

**MCP** 提供五个只读工具给 Agent 查询事件与投递。**诊断**在后台异步跑，产出的是引用了具体数据库行的只读报告。**监控**走标准 `/actuator/prometheus`，仓库里带了 Prometheus 与 Grafana 的现成配置（`observability/`）。

---

## 性能

### 问题

原来的 Delivery Worker 每次被唤醒只认领**一轮**投递。这轮领到的任务如果还在排队，就要等下一次唤醒才被继续处理——尾延迟因此被拉长到几十秒，而实际发往目标的那次 HTTP 请求只花了几毫秒。

### 改动

Worker 在成功启动一次投递后**立刻继续认领下一轮**，单次唤醒最多连续处理八轮；没有可领的任务时这一轮就结束。这是一处调度改动，没有改业务语义、没有改存储、没有改协议。

### 方法

| 项 | 设置 |
| --- | --- |
| SUT | 独立 8 核 16 GB 机器 |
| 发压机 | 独立 4 核 8 GB 机器，与 SUT 同 VPC 跨可用区 |
| 负载 | 固定速率，150 B 合成 JSON，受控 HTTP 目标 |
| A/B 轮次 | 每轮预热 30 秒、计量 60 秒，A-B-A-B-A-B 交替 |
| 稳态 | 预热 60 秒后计量 30 分钟 |
| 延迟口径 | 应用事件 `received_at` → 成功投递 `completed_at` |

对照的是同一个 jar 的两个版本：**改动前** `eventflow-p0-…` 与 **改动后** `eventflow-loop-…`。

### 数字

![40 events/s 下端到端 P95 的 A/B 对比](assets/readme/p95-ab-40fps.svg)

40 events/s、单健康目标、每版三轮交替：端到端 P95 中位数从 **44.08 s 降到 1.31 s**（约 33 倍），停发后排空从 **25–28 s 降到 1 s**。三轮样本分别是 **44.079 / 41.539 / 46.039 s** 与 **1.306 / 1.309 / 1.311 s**，同一版三轮彼此吻合。六轮全部逐 ID 对账通过：3,600 次投递、3,600 个不同的 ID 被接收。

最终制品的 30 分钟稳态：**72,000 次成功投递、0 失败、端到端 P99 1.318 s、停发后 1 s 排空**（逐 ID 对账的 74,400 包含预热部分）。

这些数字只说明**在 40 events/s 这个工况下**的差异，不是容量上限。

### 复现

仓库带了一个可移植的合成负载入口，全部使用相对路径，不含任何真实主机名或凭证：

```bash
# 独立栈
docker compose -p eventflow-perf --env-file .env \
  -f compose.yaml -f scripts/dev/compose.perf.yml \
  up -d --wait postgres kafka redis app

# 受控目标与固定速率签名发压
python3 scripts/perf/null-acceptor.py --port 3299 &
python3 scripts/perf/ingest-load.py --url http://127.0.0.1:3191 \
  --source perf-ci --secret-file ./perf-source.secret --rate 40 --seconds 60
```

`scripts/perf/payloads/ci-150b.json` 是那 150 B 合成事件，`scripts/perf/scenarios.tsv` 是固定负载表，`benchmarks/queries.sql` 是对账 SQL——它总是按本次运行的幂等键前缀过滤，所以一条查询不会数到上一次运行的结果。

---

## 桌面 / 平板 / 手机

同一个工作台，三种视口。下面的动图是浏览器视口实录，事件为合成业务数据（示例数据）。

**桌面 1440×900** — 打开规则配置并预览目标，再查看一条真实签名事件的投递状态与时间线：

![桌面视口：预览规则目标，然后查看签名事件的投递状态与时间线](assets/readme/workbench-desktop.gif)

**平板 768×1024**（响应式演示）— 从事件列表进入详情，查看投递目标与尝试记录：

![平板视口：从事件列表进入详情，查看投递目标与尝试记录](assets/readme/workbench-tablet.gif)

**手机 390×844**（响应式演示）— 从事件卡片进入详情，确认一次回放，看到批次真实创建成功：

![手机视口：从事件卡片进入详情，确认回放并看到批次创建成功](assets/readme/workbench-mobile.gif)

---

## 测试

```bash
# 单元测试与集成测试（集成测试用 Testcontainers 起真实的 PostgreSQL 与 Kafka）
./mvnw -B verify

# 浏览器测试：需要先起好隔离栈
npm --prefix workbench ci
npx playwright install chromium
npm --prefix workbench run e2e
```

`workbench/playwright.config.ts` 里的浏览器测试默认打 `http://127.0.0.1:3192`，用 `PW_ENV_FILE` 指向本地环境文件读取管理员与只读账号（默认读仓库根的 `.env`），用 `PW_REPORT_DIR` 指定 HTML 报告的输出目录（默认 `workbench/test-results/html-report`），用 `PW_BASE_URL` 换地址。端口 3192 来自 `scripts/dev/compose.perf.yml` 的隔离栈，不是默认开发栈的 3180。

CI 在 `.github/workflows/ci.yml` 里跑三件事：Maven 验证、从本 commit 构建的 jar 启动 `compose.yaml`、然后用 `scripts/dev/ci-smoke.py` 走一遍签名事件往返。CI 不调用任何在线模型，所以一个 PR 不需要凭证，也不花钱。

---

## 许可

MIT，见 [`LICENSE`](LICENSE)。

上游版权声明保留在 [`NOTICE`](NOTICE)。
