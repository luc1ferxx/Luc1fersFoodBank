# 后端面试复盘 · 从一份限量菜到商家收单

## 一分钟讲项目

> 这个项目里，顾客付款和商家收到订单分两步完成。付款时，订单、模拟支付记录、库存扣减和待发事件在同一个 PostgreSQL 事务里提交。提交后，后台把事件发到 Kafka，商家端再按订单更新收单记录。这样 Kafka 暂时写不进去，已经付款的订单还有记录可以恢复。
>
> 压测时我关心两个问题，最后一份菜会不会卖给两个人，抢这道菜会不会拖累其他顾客。在一次本地测试中，400 人抢 100 份，同时有 60 人买普通菜品。全局准入和热点菜许可是演练时打开的，默认都关闭。第一轮有 289 次请求在全局准入处超时，里面有 40 笔普通订单。把进入结算前的等待上限从 250 毫秒调到 2 秒，连接池总数保持 30，复测得到 100 笔抢购成功、300 笔售罄，普通订单 60 笔全部支付。复测还换成了后来的构建，所以结果不能只归功于等待上限。这个调整有代价，普通订单 P99 约 501 毫秒，抢购含重试的 P99 约 1.89 秒。

以上是代码与本地演练能支撑的讲法。按自己实际承担的部分选择第一人称。没有接入真实支付机构，也没有线上流量数据。

## 六个容易被追问的问题

### 1. 三台机器都认为有货，怎么防止超卖？

假设只剩一份，两个买家预检都能读到 1。提交前，数据库执行带条件的 `UPDATE ... WHERE stock_remaining >= :quantity`。第一个事务扣完提交，第二个事务更新不到行，确认仍限量且库存不足后，订单和付款等本次写入一起回滚，返回 `409 OUT_OF_STOCK`。多菜品按 ID 顺序扣，减少锁顺序冲突。把扣减放到事务末尾可以缩短热点行锁的持有时间。

热点菜许可默认关闭，演练用 `STOCK_HOT_ITEM_IDS` 列出热点菜后才生效。每个实例每道热点菜的两个许可只负责限制排队。三台实例最多有六个这样的许可，库存仍由数据库统一裁决。拿不到许可返回 `503 STOCK_BUSY`，客户端保留原来的购物车快照和幂等键再试。已成功的请求会优先重放结果。

[结算顺序](../backend/src/main/java/io/github/luc1ferxx/foodbank/service/CartService.java) · [条件更新](../backend/src/main/java/io/github/luc1ferxx/foodbank/repository/MenuItemRepository.java) · [许可释放](../backend/src/main/java/io/github/luc1ferxx/foodbank/service/HotItemAdmission.java)

### 2. 普通订单为什么也会失败？

全局准入默认关闭。设置 `ADMISSION_ENABLED=true` 后，所有结算先经过实例级的全局准入，然后才进入事务读取购物车，判断有没有热点菜品。第一道队列满了，普通顾客也要等。第一轮的 289 个 `503 SERVICE_UNAVAILABLE` 发生在这一步，和热点许可的 `503 STOCK_BUSY` 分开统计。第二轮允许在拿数据库连接前多等一会儿，也换成了后来的构建，成功吸收了这次短突发。持续超载时，延长等待会积累请求，要同时观察拒绝率、排队人数和端到端延迟。启用后的默认等待上限仍为 250 毫秒。

[全局准入](../backend/src/main/java/io/github/luc1ferxx/foodbank/security/AdaptiveAdmission.java) · [压测与重试规则](../load-tests/resilience/stock/mixed.js)

### 3. 付款提交后 Kafka 故障怎么办？重复发送呢？

Outbox 和订单同事务写入。多个发布器用 `SKIP LOCKED` 分工，等 Kafka 确认再标记已发布。进程可能在收到确认之后、更新数据库之前退出，所以恢复时允许重复投递。消费者在事务内去重并更新商家收单记录。验证时还要看每笔付款对应的收单和通知，单看消费积压为零无法判断业务结果。

演练中主动停掉一个 broker，ISR 从 3 变 2。最低同步副本要求为 2 时仍能投递。临时提高到 3 后，付款成功，发送失败，Outbox 里仍有未发布记录。恢复要求后才看到商家收单。这里证明的是该故障场景下可恢复，不能承诺所有下游都只收到一次消息。

[事件发布](../backend/src/main/java/io/github/luc1ferxx/foodbank/messaging/OutboxEventPublisher.java) · [商家收单](../backend/src/main/java/io/github/luc1ferxx/foodbank/fulfilment/merchant/MerchantInboxService.java)

### 4. 实例越多，消费就越快吗？

三个应用各开三个商家消费线程，一共九个成员。一个消费组处理同一主题时，三个分区最多同时分给三个成员。固定每秒启动 12 个下单流程，1、2、3 实例的结算 P99 分别为 23.81、38.99、62.04 毫秒。这组数据看不出峰值吞吐。要测容量，应逐级加压，同时看丢弃次数、连接池、CPU、消费积压和收单延迟。

在另一次六分区演练中，先查出应用 2 拥有分区 0 和 4，再停掉它。两个分区都由应用 3 接管，提交位点都前进，约 47 秒后对账通过。如果恰好停掉的是空闲消费者，只看成员数变化会误判接管成功。

[分区接管证据](resilience.md#proving-partition-takeover-with-six-partitions) · [探针](../load-tests/resilience/kafka/KafkaProbe.java)

### 5. Redis 挂掉，登录、缓存、限流能保证什么？

三个 Sentinel 选出新主库后，已有会话能在三台应用上继续使用。菜单变更后各实例能读到新值。单个 JVM 能合并同一缓存键的并发回源，多个 JVM 仍可能各自回源。Redis 使用异步复制，演练中会话保留不能推出所有写入都无损。限流单独验证，三个实例轮流重放同一个支付请求，前十次都返回同一笔订单，第十一次返回 429，等待六秒后重试依然是原订单。

[主从切换](../load-tests/resilience/redis/README.md) · [跨节点验证](../load-tests/resilience/faults.py)

### 6. 退款网关超时，为什么不能直接再付一次？

超时只说明没拿到确定结果。对结果未知的退款，保留原来的网关幂等键，先查账。对明确可重试的错误，按策略退避。独立线程池限制被慢调用占住的线程数，熔断器在认领退款之前暂停新任务，避免消耗尝试次数。冷却后只放一个探测请求。演练用模拟网关让每笔首次提交返回可重试失败，期间另一笔订单仍可付款，两笔退款最终各有一笔对应入账。这个熔断器按 JVM 生效，默认关闭（失败阈值为 0），演练把阈值设为 1。

[退款执行器](../backend/src/main/java/io/github/luc1ferxx/foodbank/aftersales/RefundExecutor.java) · [熔断器](../backend/src/main/java/io/github/luc1ferxx/foodbank/aftersales/RefundGatewayCircuit.java) · [实测条件与局限](resilience.md)
