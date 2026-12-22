# Luc1fer's Food Bank

[English](README.md) | 简体中文

[![CI](https://img.shields.io/github/actions/workflow/status/luc1ferxx/Luc1fersFoodBank/ci.yml?branch=master&style=for-the-badge&label=CI)](https://github.com/luc1ferxx/Luc1fersFoodBank/actions/workflows/ci.yml)

一个参照生产系统结构搭建的外卖点餐演示项目（支付和退款是模拟的），重点解决点餐系统里最难的部分：**让下单在并发、重试和故障下都保持正确**。

顾客点餐，商家接单出餐，骑手配送，管理员处理退款和故障恢复。四种角色共用一个 Spring Boot 后端和一个 React 前端。项目没有部署上线，也没有真实流量：CI 只渲染并校验 Kubernetes 清单，发布流程里的部署任务要等有了集群才打开。文中所有实测数据都来自一台笔记本上的本地运行。

> 先保证核心交易在数据库里正确提交，再把消息、通知这些副作用分发出去。

---

## 亮点

| 亮点 | 怎么做的 | 证据 |
| --- | --- | --- |
| 下单正确 | 幂等键防止重复下单；购物车行锁；菜品库存用条件更新扣减，不会超卖；金额和币种一起存 | 库存抢购压测里 400 个买家在同一瞬间抢 100 份库存，九轮都恰好 100 单成功、其余 300 单收到 `409 OUT_OF_STOCK`：最早在 Java 17 上跑了三轮（没有其他错误，库存归零），2026-12-03 在 Java 21 上把新旧两个构建各跑三轮，结果相同，新构建的 400 个请求都在 0.22–0.34 秒内得到答复（旧构建 0.28–0.41 秒）（[库存](docs/correctness.md#stock)） |
| 事务性 Outbox → Kafka | 订单变更和它的事件在同一个事务里提交；事件按订单保持顺序，有发布的 JSON Schema，每个消费者都去重 | 发布器只认领每个订单最早一条未发的事件（`FOR UPDATE SKIP LOCKED`）；10 万条未发事件压在 100 万条已发事件后面时，部分索引让认领查询从 115-225 ms 降到 0.1 ms（[ADR 0001](docs/adr/0001-order-sharding.md#what-the-repository-measured)） |
| 事件驱动的履约 | 商家接单箱、超时、骑手派单、订单完成各是一个模块，通过 Kafka 事件协作；订单状态只通过一个同步接口 `OrderLifecycleCommands` 修改 | 500 并发下，每个监听器 3 个消费线程时，已付款订单进入商家接单箱的 p95 是 2.2 秒，1 个线程时是 44 秒（[docs/operations.md](docs/operations.md#connections-listener-threads-and-the-pool)） |
| 声明式状态机 | 订单、配送、售后、退款四种生命周期各有一份声明；写入时先锁行，再按读到的状态做比较并设置 | 每个状态机都有表格测试，覆盖每个状态下的每个触发器（[订单状态](docs/correctness.md#order-state)） |
| 两级缓存 | 菜单走 Caffeine + Redis 两级缓存，提交后删除缓存并延迟双删，Redis 卡死时有熔断 | 50 并发下从 16.1k 提到 52.5k req/s，500 万次读取只有 4 次落到 PostgreSQL（[缓存](docs/correctness.md#catalog-caching)） |
| 虚拟线程 | Java 21；只有 8080 端口的请求跑在虚拟线程上，定时任务和 Kafka 消费仍用平台线程，密码哈希（BCrypt）放在专用的平台线程上，不占载体线程；改掉了 3 处在锁里阻塞、会钉住载体线程的代码 | 和 Tomcat 的 200 个线程对比（2026-12-01），各跑 1 次：吞吐不变，平台线程从 369 降到 189；500 个虚拟用户时 p95 从 480 降到 199 ms（全部来自登录变快），但购物车、下单和订单列表的 p99 上升 41%–66%；700 个虚拟用户时菜单 p99 从 260 降到 110 ms，购物车、下单和订单列表的 p99 却从约 360 涨到约 1000 ms，3 个请求等数据库连接超时返回 503（第二次运行没有出现）；JFR 没有记录到持锁挂起，只有 79 次 1–17 ms 的等锁，都在库代码里。之后两项改动前后的对比见[实测](#实测)（[docs/operations.md](docs/operations.md#request-threads-virtual-threads)） |
| 售后退款 | 商家答复、还价、平台仲裁、截止时间、退款失败重试 | [docs/after-sales.md](docs/after-sales.md) |
| 可运维 | OpenTelemetry 链路追踪、Prometheus 指标和告警、Grafana、死信重放、Kubernetes 清单、带门禁的 CI/CD；事务做到一半断线的 pod，最后一条语句后一分钟内释放行锁（服务器还在给它发结果时约两分钟），约两分钟内释放连接；主库不回话时 15 秒超时 | CI 每次都跑后端 2,000 多个测试（PostgreSQL、Kafka、Redis 用 Testcontainers 真实启动）、覆盖率门槛（行 95%、分支 86%）、SpotBugs 和 CodeQL；发布流程用 Trivy 扫镜像，有能修的 HIGH 或 CRITICAL 漏洞就失败，每周一在 master 上演练一次（[docs/testing.md](docs/testing.md)） |

表中的实测数据，除了库存抢购的重跑和虚拟线程一行，都在迁到 Java 21 之前测得（压测跑在 Java 17、Tomcat 的 200 个请求线程上），之后没有重测；“可运维”一行的测试数、覆盖率门槛和超时是现在的配置，不是测量结果。虚拟线程一行测于 2026-12-01，早于“密码哈希移出载体线程”和“会话记住顾客 id”这两项改动：当时登录的 BCrypt 校验会一直占着载体线程，购物车、下单和订单列表的每个请求都要先单独借一个数据库连接按邮箱查顾客。

---

## 架构

```mermaid
flowchart LR
  Browser[React app] -- REST + SSE --> API[Spring Boot API]
  API --> DB[(PostgreSQL)]
  API --> Redis[(Redis: sessions, cache, rate limits, push fan-out)]
  DB --> Outbox[Outbox publisher]
  Outbox --> Kafka[(Kafka)]
  Kafka --> Modules[Merchant inbox / deadlines / dispatch / notifications / after-sales]
  Modules --> DB
  Modules -. failed records .-> DLT[(Dead letters, admin replay)]
```

| 层 | 技术 |
| --- | --- |
| 前端 | React 19、严格模式 TypeScript、Vite、Vitest |
| 后端 | Java 21（请求跑在虚拟线程上）、Spring Boot 4.2、Spring Security 7、Spring Data JDBC、Flyway |
| 数据与消息 | PostgreSQL、Redis、Kafka |
| 可观测与交付 | OpenTelemetry、Prometheus、Grafana、Docker、Kubernetes（kustomize）、GitHub Actions |

---

## 下单与并发

新版点餐页先读餐厅摘要，按需取单店菜单。[改购物车和付款](docs/cart-confirmation.md)都带上购物车 ID 和版本。加菜重试复用同一个幂等键，切换餐厅时清空旧菜和添加新菜在同一笔事务里完成。另一台设备改了菜品，结算会返回 `409 CART_CHANGED` 并刷新购物车，等待用户重新确认。骑手取餐和顾客取消在订单行上判定先后，退款与回库无需等待 Kafka 通知。

[商家队列](docs/fulfilment.md)按接单截止时间分页。付款后迟迟未收单会触发[独立告警](docs/operations.md#17-merchant-receipts-and-admission)。[模拟退款](docs/after-sales.md)在回包丢失后先查账，死信重放只允许当前轮次的失败更新状态。

[本地验证与压测方法](docs/checkout-benchmarks.md)覆盖库存批量预检、菜单响应体和付款到商家收单的延迟。配送列表每页 100 条时，PostgreSQL 实测查询次数从 101 次降到 2 次。在每次都重新登录的 500 虚拟用户本地压测中（每种设置跑三次，取中位数），打开自适应限流后，商家收单 P95 从 19.97 秒降到 0.59 秒。每秒成功结算从 158.1 降到 133.3，登录 P99 从 542 毫秒升到 1,621 毫秒。去掉结算闸门的对照构建结果相同，这个场景里起作用的只是对密码哈希线程的限制。结算闸门在单个实例被结算压满时才起作用：它拒绝约五分之一的结算，把收单 P95 保持在 0.9 秒；同一实例不设闸门，每秒多收约三分之一的付款，商家收单却没有变快（两边都是每秒约 163 单），延迟随过载持续而增长，60 秒的满载阶段结束时已落后 16 到 18 秒。该功能默认关闭。

[多实例压测和故障演练](docs/resilience.md)固定数据库连接总数为 30，分别跑 1、2、3 个应用实例，核对支付、商家收单和通知。另有热点菜品抢购、Redis Sentinel 主从切换、Kafka 主分区故障及消费者接管、退款网关熔断和跨实例限流。[复现脚本](load-tests/resilience/README.md)只操作独立的本地容器。

在三实例、六分区的本机混合压测中，400 人抢 100 份菜，另有 60 人同时购买普通菜品。开启全局准入后，等待上限为 250 毫秒时，289 次结算请求被拒绝。调到 2 秒并换用后来的构建复测，100 笔抢购支付成功，300 笔售罄，60 笔普通订单都成功。普通订单 P99 为 501 毫秒，热点请求含重试的 P99 为 1.89 秒。之后在同一个提交上对照（不设闸门的是另打的包）：等待 2 秒和完全不设闸门都能通过，250 毫秒仍然失败。短突发里闸门只是把排队挪到连接池之外（突发期间最慢的购物车读取约 0.1 秒，不设闸门 0.4 到 0.6 秒）。全局准入默认关闭，启用后的默认等待上限仍为 250 毫秒。

---

## 实测

都在一台 15 核笔记本上测，Docker 服务和压测工具也在这台机器上跑；压测用 k6，不是压测的行会写明怎么测的（Chromium 浏览器、psql 或 Testcontainers 上的 JUnit 探针）。每行都链接到测量条件。写了 2026 年 12 月日期的数据来自 Java 21 构建；没写日期的早于迁到 Java 21（其中的压测跑在 Java 17、Tomcat 的 200 个请求线程上），之后没有重测。2026-12-12 之前的下单流程压测用的是脚本旧的请求组合，现在用 `CATALOG=full CART_CONFIRM=legacy` 复现。亮点表里已经有的数据（库存抢购、Outbox 认领、消费线程、缓存、虚拟线程）这里不再重复。

| 测什么 | 结果 | 详情 |
| --- | --- | --- |
| 结算前的库存预检，20 种限量菜全部有货（PostgreSQL 16 上的 JUnit 探针，2026-12-12） | SELECT 从 21 次降到 1 次（1 种、5 种时 2 → 1、6 → 1）；只算预检，不是整个结算 | [测量方法](docs/checkout-benchmarks.md#how-many-times-does-the-early-check-read-postgresql) |
| 点餐页首屏：餐厅列表加一份菜单，1,000 家店、1 万道菜（复制演示数据生成；JUnit 探针，2026-12-12） | 两次未压缩 JSON 合计从 3,051,108 降到 182,791 字节（降 94%），冷缓存回源 1,001 → 2 次；演示数据的 3 家店是 10,500 → 3,533 字节 | [测量方法](docs/checkout-benchmarks.md#how-much-does-the-page-fetch-before-the-first-menu-is-shown) |
| 每秒发起 120 个下单流程、持续 65 秒，每次都登录，用现在的请求组合（2026-12-12） | 付款 7,800 笔，全部进了商家收件箱，付款到收单 P95 572 ms，结算 P99 71.4 ms；只跑了一次 | [本地结果](docs/checkout-benchmarks.md#local-results-2026-12-12) |
| 访客用 Chromium 浏览器打开页面，前端文件加缓存和 gzip 前后对比（2026-12-11） | 首次访问传输 353 → 123 KB（JS 包 298 → 89 KB）；再次访问从 15 个请求、342 KB 降到 2 个请求、1.7 KB（菜单的 30 秒过后返回 `304` 时是 4 个请求、2.3 KB） | [缓存](docs/correctness.md#catalog-caching) |
| 已登录浏览器的公开读取（页面、静态文件、菜单、一个 `404`），不再读会话前后对比（2026-12-11） | 每个请求发给 Redis 的会话命令从 6 条降到 0，`/me` 和 `/cart` 仍是 4 条；Redis 暂停时，JS 包和还在 L1 缓存里的菜单 2–3 毫秒返回 `200`，原来是 2 秒后返回 `500`，`/cart` 0.5 秒失败，原来要 1.5 秒 | 同上 |
| 下单流程（登录、菜单、购物车、结算、订单列表），300 个虚拟用户 | 820 req/s，p95 82 ms，p99 270 ms，没有失败的请求 | [监听线程和连接池](docs/operations.md#connections-listener-threads-and-the-pool) |
| 同样的流程，500 个虚拟用户 | 1,120 req/s；瓶颈是机器的 CPU，数据库连接 20 个和 30 个一样 | 同上 |
| 密码哈希改到专用线程、会话记住顾客 id，前后对比（2026-12-03） | 一个 2 核容器，50 个每轮都登录的虚拟用户（改动前跑两次，改动后一次）：登录以外的请求 p95 从 133–155 降到 5 ms，p99 从 228–319 降到 24 ms，登录 p95 从 213–241 降到 145 ms，131 → 141 req/s；复用会话、每秒 28 轮时两个构建都没有等待（p99 7.4 ms），连接池借出的连接少 17%；500 个虚拟用户把笔记本的 15 个核跑满时（两组）：购物车、下单和订单列表的 p99 降 29%–44%，但菜单 p99 升 29%–37%，登录中位数变慢，已付款订单进入商家接单箱的 p95 从 5.6–7.0 秒变成 42–45 秒 | [虚拟线程](docs/operations.md#request-threads-virtual-threads) |
| 50 万条已发布事件上的 Outbox，前后对比（在 PostgreSQL 16 上用 psql 测，2026-12-11） | 表的统计信息早于积压时，认领 200 条事件：积压 2,000、10,000、100,000 条时分别要 51–59 ms、226–234 ms 和 3.5 s，改后 0.3–0.5 ms；每个 pod 每小时一次的清理（仍有 10 万条待发）从 63–79 ms 降到 0.01–2.3 ms；去掉了每次抓取指标时对已发布行的计数（11–30 ms） | [事件契约与按聚合排序](docs/operations.md#8-event-contracts-and-per-aggregate-order-v9-v9_2-v13-v14) |
| 一个 pod 的监控开销，前后对比（2026-12-11） | 连着 broker 时指标序列从 5,093 降到 1,093（Kafka 客户端指标 4,028 → 99），一次抓取 1,125 → 200 KB；已登录循环里每个请求的 CPU 180 → 154 µs（9,293 → 9,922 请求/秒）；没有 broker 时启动日志 92,523 → 511 行（[日志](docs/operations.md#logs)） | [指标与管理端口](docs/operations.md#metrics-and-the-management-port) |
| 一个 pod 按基础配额（1Gi、2 CPU），G1，堆占限额的 75% | 30 个虚拟用户时下单流程 79 req/s，GC 停顿平均 5 ms、最长 9 ms；约 120 req/s 饱和（100 个虚拟用户：p95 1.2 s，0.18% 失败，峰值 696 MiB） | [容器镜像](docs/operations.md#3-container-image) |
| 1Gi 的 pod 堆被占满，前后对比（2026-12-11） | 堆占限额 75% 时：堆还没满就被内核 OOM 杀掉（exit 137；4 秒前堆已提交 685 MiB，上限 768 MiB），没有堆转储，也没有日志；55% 时：抛出 `OutOfMemoryError`，3–4 秒写出 39–41 MB 的堆转储后 exit 3，30 和 100 个虚拟用户下匿名内存比限额低 89–101 MiB | [容器镜像](docs/operations.md#3-container-image) |
| 一个 pod（2 CPU）跑满 CPU，数据库连接 18 个对比 30 个（2026-12-11） | 907–915 对 918–928 req/s（各两次），应用内 p95 25.6 对 25.3 ms（各一次），没有连接超时；借一次连接平均等 0.8–1.0 对 0.2–0.3 ms（400 个只登录一次的虚拟用户） | [Kubernetes](docs/operations.md#4-kubernetes) |

---

## 快速开始

需要 Java 21、Node（24 系列要 24.15 以上；22 系列的 22.22.2 以上或 26 以上也行，Node 23 和 25 不行）和 Docker。

```sh
# 1. 启动 PostgreSQL（5433）、Redis（6379）和 Kafka（9092）
(cd backend && docker compose up -d)

# 2. 安装前端依赖（后端启动时会顺带构建前端，所以要先装）
(cd frontend && npm ci)

# 3. 启动后端，带演示餐厅和账号
(cd backend && FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo ./gradlew bootRun)

# 4. 启动前端开发服务器
(cd frontend && npm start)
```

打开：
- [http://localhost:3000](http://localhost:3000)：应用；
- [http://localhost:8080/swagger-ui/index.html](http://localhost:8080/swagger-ui/index.html)：接口文档。

| 演示账号 | 密码 | 角色 |
| --- | --- | --- |
| `demo@example.com` | `demo123` | 顾客和管理员 |

演示数据（`backend/src/main/resources/db/demo`）还为每家餐厅建了一个商家账号，另有三个在岗的骑手账号；账号列表和管理员怎么再开账号见 [docs/fulfilment.md](docs/fulfilment.md#provisioning-merchants-and-riders)。同一个浏览器的所有标签页共用一个登录，想同时扮演两个角色，就再开一个浏览器或无痕窗口。

**不想装 PostgreSQL 和 Kafka：** 装好前端依赖后，`(cd backend && SPRING_PROFILES_ACTIVE=h2 ./gradlew bootRun)` 用 H2 内存数据库启动后端，但仍然需要 Redis。会话存在 Redis 里，而 H2 数据库每次启动都是新的，所以重启后端后要先退出再重新登录。再加上 `demo` 配置（`h2,demo`），售后的答复截止时间会从几小时缩短到几分钟，方便演示，见 [docs/after-sales.md](docs/after-sales.md#after-sales-demo)。

### 各角色能看到什么

| 角色 | 工作台 |
| --- | --- |
| 顾客 | 菜单、购物车、结算、订单及其历史、通知、退款申请 |
| 商家 | 本店订单（接单、拒单、开始制作）和本店的退款申请 |
| 骑手 | 上下班开关和自己的配送（已取餐、已送达） |
| 管理员 | 商家和骑手账号、订单工具、死信重放、退款仲裁和重试 |

有多个角色的用户用标签页切换工作台，详见 [docs/frontend-workspaces.md](docs/frontend-workspaces.md)。

---

## 测试

```sh
# 后端（Testcontainers 测试需要 Docker）
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon)

# 前端
(cd frontend && npm ci && npm run typecheck && npm run lint && npm test && npm run build)
```

CI 还会跑覆盖率门槛、SpotBugs、CodeQL 和配置检查，所有命令见 [docs/testing.md](docs/testing.md)。

---

## 项目结构

```text
backend/        Spring Boot 应用：控制器、服务、履约模块、售后、消息、Flyway 迁移
frontend/       React + TypeScript 前端
deploy/         Kubernetes 清单和可观测性套件（Prometheus、Grafana、Tempo）
load-tests/     k6 压测、测量用的脚本（bench/）和多实例故障演练（resilience/）
docs/           设计说明、运维手册和 ADR
```

---

## 文档

[后端面试复盘](docs/backend-interview.zh-CN.md)从一次限量菜品抢购讲到 Kafka 接管、Redis 故障和退款对账，附源码与实测条件。

下面的文档是英文的，只有 `docs/adr/` 里编号 0002 的设计记录主要是中文。

| 主题 | 位置 |
| --- | --- |
| 接口列表 | [docs/api.md](docs/api.md) |
| 下单、库存、金额、时间、订单状态、Outbox、事件契约、缓存、读写分离、安全与限流 | [docs/correctness.md](docs/correctness.md) |
| 购物车确认：每次修改和结算都带购物车 ID 和版本 | [docs/cart-confirmation.md](docs/cart-confirmation.md) |
| 下单路径的测量：库存预检、首屏、付款到商家收单、准入 | [docs/checkout-benchmarks.md](docs/checkout-benchmarks.md) |
| 多实例故障演练：热点菜、Redis Sentinel、Kafka 主分区故障、分区接管、退款熔断 | [docs/resilience.md](docs/resilience.md) |
| 履约：商家接单箱、超时、派单、乱序事件 | [docs/fulfilment.md](docs/fulfilment.md) |
| 售后退款 | [docs/after-sales.md](docs/after-sales.md) |
| 推送（SSE） | [docs/push-signals.md](docs/push-signals.md) |
| 数据层：分区、订单号、分库分表方案 | [docs/data-tier.md](docs/data-tier.md) |
| 前端工作台 | [docs/frontend-workspaces.md](docs/frontend-workspaces.md) |
| 测试和常用命令 | [docs/testing.md](docs/testing.md) |
| 部署、可观测性、CI/CD、运维手册 | [docs/operations.md](docs/operations.md) |
| 设计决策 | [docs/adr/](docs/adr/)（0001 分库分表，0002 状态机与售后，0003 推送） |
| 已知局限 | [docs/limitations.md](docs/limitations.md) |
| 给贡献者和 AI 编程助手的代码约定 | [AGENTS.md](AGENTS.md) |

---

## 局限

这是演示项目，有些部分是模拟的或没有做：

- 支付和退款是模拟的。
- 没有税费、折扣、小费和汇率换算。
- 菜单不显示库存，售罄要到付款时才知道；购物车不占库存。
- Kafka 是“至少一次”投递，靠消费者去重。
- 推送尽力而为，轮询兜底。
- 分库分表只有设计（[ADR 0001](docs/adr/0001-order-sharding.md)），没有实现。

完整列表见 [docs/limitations.md](docs/limitations.md)。

---

## 许可

[MIT](LICENSE)
