# Java FlowDoc 注解风格指南

## 注释语法

| 位置 | 语法 | 说明 |
|------|------|------|
| 文档注释（方法级） | `/** ... */` | 标准 Javadoc，写在方法签名上方 |
| 行注释（方法体内） | `// @flow` | 单行注释，紧贴对应代码 |

## 引擎支持

✅ 完整支持——可解析、渲染图表、规约检查。

## 格式约定

- `/**` 独占一行，` */` 独占一行
- 每个标签独占一行，以 ` * ` 开头
- 标签之间不空行
- 文档注释与下方方法签名之间**不空行**（紧贴）
- 所有标签值使用**简体中文**（技术术语如 JWT、Redis、Lua 等保留原文）
- 行注释 `// @flow` 缩进到**所在代码层级**（不统一左对齐）
- 行注释与对应代码之间不空行（紧贴）

标签顺序遵循 [ANNOTATIONS.md](../ANNOTATIONS.md) 中的通用约定。

## 注解风格限定

### 1. 行注释位置

内联步骤写在对应代码**紧上方**，不空行：

```java
// @flow 校验请求参数
validateRequest(req);
// @flow 锁定库存 [to:StockService]
stockService.lock(req.items());
```

- 步骤描述与代码之间**不空行**，保持紧贴关系
- 步骤之间可以有空行（代码本身有逻辑分段时）

### 2. 分支 (if/switch)

`// @flow.branch` 写在 `if` 或 `switch` 上方，各路径内的 `// @flow` 正常缩进：

```java
// @flow.branch 是否为预售订单
if (order.isPresale()) {
    // @flow 校验预售活动有效性
    activityService.assertActive(order.activityId());
} else {
    // @flow 校验商品库存
    stockService.checkAvailability(order.items());
}
```

```java
// @flow.branch 判断支付方式
switch (req.payMethod()) {
    case BALANCE {
        // @flow 校验账户余额 [to:AccountService]
        if (!accountService.hasSufficientBalance(req.userId(), req.amount())) {
            throw new DataException("账户余额不足");
        }
    }
    case CARD, THIRD_PARTY {
        // @flow 校验支付渠道可用性 [to:PayChannelService]
        if (!payChannelService.isAvailable(req.payMethod())) {
            throw new ServiceException("支付渠道暂不可用");
        }
        // @flow 校验支付限额
        limitService.check(req.userId(), req.amount());
    }
}
```

### 3. 循环 (for/while)

`// @flow.loop` 写在循环语句上方，循环体内的步骤正常缩进：

```java
// @flow.loop 遍历订单商品逐项预扣
for (OrderItem item : items) {
    // @flow 检查库存 [to:StockDB]
    stockRepo.check(item.skuId(), item.qty());
    // @flow 预扣库存 [to:StockDB]
    stockRepo.reserve(item.skuId(), item.qty());
}
```

### 4. 异常捕获 (try-catch)

`// @flow.catch` 写在 `try` 上方，`try`/`catch`/`finally` 块内的步骤正常标注：

```java
// @flow.catch 调用支付网关
try {
    // @flow 调用支付网关 [to:PayGateway]
    payGateway.charge(req);
    // @flow 更新账户余额
    accountService.debit(req.userId(), req.amount());
} catch (GatewayTimeoutException e) {
    // @flow 触发异步对账
    reconcileService.scheduleAsync(req.traceId());
    throw e;
} catch (InsufficientBalanceException e) {
    // @flow 返回余额不足错误
    throw new BizException("余额不足");
} finally {
    // @flow 记录支付日志 [to:AuditLog]
    auditLog.record(req);
}
```

### 5. 方向标记

用 `[from:Actor]` 和 `[to:Actor]` 标记消息的发送方和接收方（用于时序图泳道）：

```java
// @flow 发送通知 [to:NotifyService]
notifyService.send(userId, message);

// @flow 接收用户请求 [from:User]
```

- `[to:X]` 表示本方法调用 X
- `[from:X]` 表示本方法被 X 调用（较少用，通常 actor 列表已隐含）
- 标记紧跟在描述文字后面，不留空格

### 6. 入口方法（Controller）

Spring MVC Controller 方法作为入口，包含完整的文档注释标签：

```java
// OrderController 是 @RestController → layer = Controller
/**
 * @flow.id     order.create.v1
 * @flow.summary 处理用户下单
 * @flow.group  订单管理
 * @flow.layer  Controller
 * @flow.tag   事务, 外部依赖
 * @flow.actor  User, OrderController, StockService, PayGateway, NotifyService
 * @flow.error  DataException 参数校验失败或库存不足，返回错误提示
 * @flow.error  GatewayTimeoutException 支付网关超时，触发异步对账
 * @flow.note   步骤 2-3 在同一数据库事务内执行
 */
@PostMapping("/orders")
public Result<Order> createOrder(@Valid @RequestBody OrderRequest req) {
    // @flow.branch 判断支付方式
    switch (req.payMethod()) {
        case BALANCE {
            // @flow 校验账户余额 [to:AccountService]
            if (!accountService.hasSufficientBalance(req.userId(), req.amount())) {
                throw new DataException("账户余额不足");
            }
        }
        case CARD, THIRD_PARTY {
            // @flow 校验支付渠道 [to:PayChannelService]
            if (!payChannelService.isAvailable(req.payMethod())) {
                throw new ServiceException("支付渠道暂不可用");
            }
            // @flow 校验支付限额
            limitService.check(req.userId(), req.amount());
        }
    }
    // @flow 调用支付网关扣款 [to:PayGateway]
    payGateway.charge(req);
    // @flow 持久化订单
    orderRepo.save(Order.from(req));
    // @flow 发送下单通知 [to:NotifyService]
    notifyService.send(req.userId(), "订单已创建");
    return Result.ok();
}
```

### 7. 业务方法（Service）

Service 层方法按需添加注解，侧重步骤描述：

```java
// StockService 是 @Service → layer = Service
/**
 * @flow.id     stock.batch.reserve.v1
 * @flow.summary 批量预扣商品库存
 * @flow.layer  Service
 * @flow.actor  StockService, StockDB
 * @flow.error  InsufficientStockException 某商品库存不足，回滚已锁定的库存
 */
public void reserveBatch(List<OrderItem> items) {
    // @flow.loop 遍历订单商品逐项预扣
    for (OrderItem item : items) {
        // @flow 检查库存 [to:StockDB]
        stockRepo.check(item.skuId(), item.qty());
        // @flow 预扣库存 [to:StockDB]
        stockRepo.reserve(item.skuId(), item.qty());
    }
}
```

### 8. 私有辅助方法

私有方法同样按需添加完整注解：

```java
/**
 * @flow.summary 校验订单请求
 * @flow.error  IllegalArgumentException 参数缺失或格式非法
 */
private void validateOrderRequest(OrderRequest req) {
    // @flow 校验必填字段非空
    Assert.notNull(req.userId(), "userId 不能为空");
    Assert.notEmpty(req.items(), "订单商品不能为空");

    // @flow.branch 是否为预售订单
    if (req.type() == OrderType.PRESALE) {
        // @flow 校验预售活动有效性
        activityService.assertActive(req.activityId());
    }
}
```

### 9. 不需要注解的方法

以下方法不添加任何 `@flow.*` 注解：

```java
// Getter —— 不注解
public String getName() { return this.name; }

// Setter —— 不注解
public void setName(String name) { this.name = name; }

// 简单构造器 —— 不注解
public Order() { this.status = OrderStatus.PENDING; }

// 单行委托 —— 不注解
@Override
public OrderVO toVO(Order order) { return converter.toVO(order); }
```
