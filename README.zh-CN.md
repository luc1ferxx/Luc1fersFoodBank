# Luc1fer's Food Bank

[English](README.md) | 简体中文

一个按生产环境要求搭建的外卖点餐平台（演示项目），重点解决点餐系统里最难的部分：**让下单在并发、重试和故障下都保持正确**。

顾客点餐，商家接单出餐，骑手配送，管理员处理退款和故障恢复。四种角色共用一个 Spring Boot 后端和一个 React 前端。

> 先保证核心交易在数据库里正确提交，再把消息、通知这些副作用分发出去。

---

## 亮点

| 亮点 | 怎么做的 | 证据 |
| --- | --- | --- |
| 下单正确 | 幂等键防止重复下单；购物车行锁；菜品库存用条件更新扣减，不会超卖；金额和币种一起存 | 400 个买家在同一瞬间抢 100 份库存，跑了三轮，每轮都恰好 100 单成功、其余 300 单收到 `409 OUT_OF_STOCK`、库存归零（[库存](docs/correctness.md#stock)） |
| 事务性 Outbox → Kafka | 订单变更和它的事件在同一个事务里提交；事件按订单保持顺序，有发布的 JSON Schema，每个消费者都去重 | 发布器只认领每个订单最早一条未发的事件（`FOR UPDATE SKIP LOCKED`）；10 万条未发事件压在 100 万条已发事件后面时，部分索引让认领查询从 115-225 ms 降到 0.1 ms（[ADR 0001](docs/adr/0001-order-sharding.md#what-the-repository-measured)） |
| 事件驱动的履约 | 商家接单箱、超时、骑手派单、订单完成各是一个模块，通过 Kafka 事件协作；订单状态只通过一个同步接口 `OrderLifecycleCommands` 修改 | 500 并发下，每个监听器 3 个消费线程时，已付款订单进入商家接单箱的 p95 是 2.2 秒，1 个线程时是 44 秒（[docs/operations.md](docs/operations.md#connections-listener-threads-and-the-pool)） |
| 声明式状态机 | 订单、配送、售后、退款四种生命周期各有一份声明；写入时先锁行，再按读到的状态做比较并设置 | 每个状态机都有表格测试，覆盖每个状态下的每个触发器（[订单状态](docs/correctness.md#order-state)） |
| 两级缓存 | 菜单走 Caffeine + Redis 两级缓存，提交后删除缓存并延迟双删，Redis 卡死时有熔断 | 50 并发下从 16.1k 提到 52.5k req/s，500 万次读取只有 4 次落到 PostgreSQL（[缓存](docs/correctness.md#catalog-caching)） |
| 虚拟线程 | Java 21；只有 8080 端口的请求跑在虚拟线程上，定时任务和 Kafka 消费仍用平台线程，密码哈希（BCrypt）放在专用的平台线程上，不占载体线程；改掉了 3 处在锁里阻塞、会钉住载体线程的代码 | 和 Tomcat 的 200 个线程对比，各跑 1 次：吞吐不变，平台线程从 369 降到 189；500 个虚拟用户时 p95 从 480 降到 199 ms（全部来自登录变快），但购物车、下单和订单列表的 p99 上升 41%–66%；700 个虚拟用户时菜单 p99 从 260 降到 110 ms，购物车、下单和订单列表的 p99 却从约 360 涨到约 1000 ms，3 个请求等数据库连接超时返回 503（第二次运行没有出现）；JFR 没有记录到持锁挂起，只有 79 次 1–17 ms 的等锁，都在库代码里。2026-12-03 对比“密码哈希移出载体线程、会话记住顾客 id”前后的两个构建：2 核容器里 50 个每轮都登录的虚拟用户（改动前 2 次、改动后 1 次），登录以外的请求 p95 从 133–155 降到 5 ms、p99 从 228–319 降到 24 ms，登录 p95 从 213–241 降到 145 ms；500 个虚拟用户把笔记本的 15 个核跑满时（两组），购物车、下单和订单列表的 p99 下降 29%–44%，但菜单 p99 上升 29%–37%、登录中位数变慢，已付款订单进入商家接单箱的 p95 从 5.6–7.0 秒变成 42–45 秒（[docs/operations.md](docs/operations.md#request-threads-virtual-threads)） |
| 售后退款 | 商家答复、还价、平台仲裁、截止时间、退款失败重试 | [docs/after-sales.md](docs/after-sales.md) |
| 可运维 | OpenTelemetry 链路追踪、Prometheus 指标和告警、Grafana、死信重放、Kubernetes 清单、带门禁的 CI/CD | CI 每次都跑后端 1800 多个测试（PostgreSQL、Kafka、Redis 用 Testcontainers 真实启动）、覆盖率门槛、SpotBugs 和 CodeQL（[docs/testing.md](docs/testing.md)） |

除虚拟线程一行外，表中的数据都在迁到 Java 21 之前测得（压测跑在 Java 17、Tomcat 的 200 个请求线程上），之后没有重测。虚拟线程一行的前一半测于 2026-12-01，早于“密码哈希移出载体线程”和“会话记住顾客 id”这两项改动：当时登录的 BCrypt 校验会一直占着载体线程，购物车、下单和订单列表的每个请求都要先单独借一个数据库连接按邮箱查顾客。后一半测于 2026-12-03，对比的是这两项改动前后的两个构建。

---

## 技术栈

| 层 | 技术 |
| --- | --- |
| 前端 | React 19、严格模式 TypeScript、Vite、Vitest |
| 后端 | Java 21（请求跑在虚拟线程上）、Spring Boot 4.2、Spring Security 7、Spring Data JDBC、Flyway |
| 数据与消息 | PostgreSQL、Redis、Kafka |
| 可观测与交付 | OpenTelemetry、Prometheus、Grafana、Docker、Kubernetes（kustomize）、GitHub Actions |

---

## 快速开始

需要 Java 21、Node 24 和 Docker。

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

演示数据（`backend/src/main/resources/db/demo`）还为每家餐厅建了一个商家账号，另有三个骑手账号。

**不想装 PostgreSQL 和 Kafka：** 装好前端依赖后，`(cd backend && SPRING_PROFILES_ACTIVE=h2 ./gradlew bootRun)` 用 H2 内存数据库启动后端，但仍然需要 Redis。会话存在 Redis 里，而 H2 数据库每次启动都是新的，所以重启后端后要重新登录。

---

## 测试

```sh
# 后端（Testcontainers 测试需要 Docker）
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon)

# 前端
(cd frontend && npm ci && npm run typecheck && npm run lint && npm test && npm run build)
```

---

## 文档

下面的文档是英文的，只有 `docs/adr/` 里编号 0002 的设计记录主要是中文。

| 主题 | 位置 |
| --- | --- |
| 接口列表 | [docs/api.md](docs/api.md) |
| 下单、库存、金额、时间、订单状态、Outbox、事件契约、缓存、读写分离、安全与限流 | [docs/correctness.md](docs/correctness.md) |
| 履约：商家接单箱、超时、派单、乱序事件 | [docs/fulfilment.md](docs/fulfilment.md) |
| 售后退款 | [docs/after-sales.md](docs/after-sales.md) |
| 推送（SSE） | [docs/push-signals.md](docs/push-signals.md) |
| 数据层：分区、订单号、分库分表方案 | [docs/data-tier.md](docs/data-tier.md) |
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
