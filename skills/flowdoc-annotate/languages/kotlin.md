# Kotlin FlowDoc 注解风格指南

## 注释语法

| 位置 | 语法 | 说明 |
|------|------|------|
| 文档注释（方法级） | `/** ... */` | KDoc，写在 `fun` 签名上方 |
| 行注释（方法体内） | `// @flow` | 单行注释，紧贴对应代码 |

## 引擎支持

⚠️ 规划中——暂不支持解析与图表渲染。

## 格式约定

- `/**` 独占一行，` */` 独占一行
- 每个标签独占一行，以 ` * ` 开头，标签间不空行
- 文档注释与 `fun` 签名之间**不空行**（紧贴）
- 所有标签值使用**简体中文**
- 行注释 `// @flow` 缩进到**所在代码层级**
- 行注释与对应代码之间不空行

标签顺序遵循 [ANNOTATIONS.md](../ANNOTATIONS.md) 中的通用约定。

## 注解风格限定

### 1. 行注释位置

内联步骤写在对应代码**紧上方**，不空行：

```kotlin
// @flow 校验请求参数
validateRequest(req)
// @flow 锁定库存 [to:StockService]
stockService.lock(req.items)
```

### 2. 分支 (if/when)

```kotlin
// @flow.branch 判断支付方式
when (req.payMethod()) {
    PayMethod.BALANCE -> {
        // @flow 校验账户余额 [to:AccountService]
        if (!accountService.hasSufficientBalance(req.userId(), req.amount())) {
            throw DataException("账户余额不足")
        }
    }
    PayMethod.CARD, PayMethod.THIRD_PARTY -> {
        // @flow 校验支付渠道 [to:PayChannelService]
        if (!payChannelService.isAvailable(req.payMethod())) {
            throw ServiceException("支付渠道暂不可用")
        }
        // @flow 校验支付限额
        limitService.check(req.userId(), req.amount())
    }
}
```

### 3. 循环 (for/while)

```kotlin
// @flow.loop 遍历订单商品逐项预扣
for (item in items) {
    // @flow 检查库存 [to:StockDB]
    stockRepo.check(item.skuId, item.qty)
    // @flow 预扣库存 [to:StockDB]
    stockRepo.reserve(item.skuId, item.qty)
}
```

### 4. 异常捕获 (try-catch)

```kotlin
// @flow.catch 调用支付网关
try {
    // @flow 调用支付网关 [to:PayGateway]
    payGateway.charge(req)
} catch (e: GatewayTimeoutException) {
    // @flow 触发异步对账
    reconcileService.scheduleAsync(req.traceId)
    throw e
} finally {
    // @flow 记录支付日志 [to:AuditLog]
    auditLog.record(req)
}
```

### 5. 完整示例：Ktor 入口方法

```kotlin
// OrderController 处理 HTTP 路由 → layer = Controller
/**
 * @flow.id     order.create.v1
 * @flow.summary 处理用户下单
 * @flow.group  订单管理
 * @flow.layer  Controller
 * @flow.tag   事务, 外部依赖
 * @flow.actor  User, OrderController, StockService, PayGateway, NotifyService
 * @flow.error  DataException 参数校验失败或库存不足
 * @flow.error  GatewayTimeoutException 支付网关超时
 * @flow.note   步骤 2-3 在同一数据库事务内执行
 */
suspend fun createOrder(req: OrderRequest): Result<Order> {
    // @flow.branch 判断支付方式
    when (req.payMethod()) {
        PayMethod.BALANCE -> {
            // @flow 校验账户余额 [to:AccountService]
            if (!accountService.hasSufficientBalance(req.userId(), req.amount())) {
                throw DataException("账户余额不足")
            }
        }
        PayMethod.CARD, PayMethod.THIRD_PARTY -> {
            // @flow 校验支付渠道 [to:PayChannelService]
            if (!payChannelService.isAvailable(req.payMethod())) {
                throw ServiceException("支付渠道暂不可用")
            }
            // @flow 校验支付限额
            limitService.check(req.userId(), req.amount())
        }
    }
    // @flow 调用支付网关 [to:PayGateway]
    payGateway.charge(req)
    // @flow 持久化订单
    orderRepo.save(Order.from(req))
    // @flow 发送下单通知 [to:NotifyService]
    notifyService.send(req.userId(), "订单已创建")
    return Result.ok()
}
```

### 6. 不需要注解的方法

```kotlin
// data class 自动生成的 getter —— 不注解
data class User(val name: String, val age: Int)

// 单表达式函数（单行） —— 不注解
fun toVO(order: Order) = converter.toVO(order)

// init 块（构造初始化） —— 不注解
init { this.status = OrderStatus.PENDING }
```
