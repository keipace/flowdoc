# TypeScript FlowDoc 注解风格指南

## 注释语法

| 位置 | 语法 | 说明 |
|------|------|------|
| 文档注释（方法级） | `/** ... */` | JSDoc，写在函数/方法签名上方 |
| 行注释（方法体内） | `// @flow` | 单行注释，紧贴对应代码 |

## 引擎支持

⚠️ 规划中——暂不支持解析与图表渲染。

## 格式约定

- `/**` 独占一行，` */` 独占一行
- 每个标签独占一行，以 ` * ` 开头，标签间不空行
- 文档注释与函数/方法签名之间**不空行**（紧贴）
- 所有标签值使用**简体中文**
- 行注释 `// @flow` 缩进到**所在代码层级**
- 行注释与对应代码之间不空行

标签顺序遵循 [ANNOTATIONS.md](../ANNOTATIONS.md) 中的通用约定。

## 注解风格限定

### 1. 行注释位置

内联步骤写在对应代码**紧上方**，不空行：

```typescript
// @flow 校验请求参数
validateRequest(req);
// @flow 锁定库存 [to:StockService]
stockService.lock(req.items);
```

### 2. 分支 (if/switch)

```typescript
// @flow.branch 判断支付方式
switch (req.payMethod) {
    case PayMethod.BALANCE:
        // @flow 校验账户余额 [to:AccountService]
        if (!(await accountService.hasSufficientBalance(req.userId, req.amount))) {
            throw new DataException('账户余额不足');
        }
        break;
    case PayMethod.CARD:
    case PayMethod.THIRD_PARTY:
        // @flow 校验支付渠道 [to:PayChannelService]
        if (!(await payChannelService.isAvailable(req.payMethod))) {
            throw new ServiceException('支付渠道暂不可用');
        }
        // @flow 校验支付限额
        await limitService.check(req.userId, req.amount);
        break;
}
```

### 3. 循环 (for/while)

```typescript
// @flow.loop 遍历订单商品逐项预扣
for (const item of items) {
    // @flow 检查库存 [to:StockDB]
    await stockRepo.check(item.skuId, item.qty);
    // @flow 预扣库存 [to:StockDB]
    await stockRepo.reserve(item.skuId, item.qty);
}
```

### 4. 异常捕获 (try-catch)

```typescript
// @flow.catch 调用支付网关
try {
    // @flow 调用支付网关 [to:PayGateway]
    await payGateway.charge(req);
} catch (e) {
    if (e instanceof GatewayTimeoutException) {
        // @flow 触发异步对账
        await reconcileService.scheduleAsync(req.traceId);
    }
    throw e;
} finally {
    // @flow 记录支付日志 [to:AuditLog]
    await auditLog.record(req);
}
```

### 5. 完整示例：NestJS 入口方法

```typescript
// OrderController 是 @Controller → layer = Controller
@Controller('orders')
export class OrderController {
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
  @Post()
  async createOrder(@Body() req: OrderRequest): Promise<Result<Order>> {
    // @flow.branch 判断支付方式
    switch (req.payMethod) {
      case PayMethod.BALANCE:
        // @flow 校验账户余额 [to:AccountService]
        if (!(await this.accountService.hasSufficientBalance(req.userId, req.amount))) {
          throw new DataException('账户余额不足');
        }
        break;
      case PayMethod.CARD:
      case PayMethod.THIRD_PARTY:
        // @flow 校验支付渠道 [to:PayChannelService]
        if (!(await this.payChannelService.isAvailable(req.payMethod))) {
          throw new ServiceException('支付渠道暂不可用');
        }
        // @flow 校验支付限额
        await this.limitService.check(req.userId, req.amount);
        break;
    }
    // @flow 调用支付网关 [to:PayGateway]
    await this.payGateway.charge(req);
    // @flow 持久化订单
    await this.orderRepo.save(Order.from(req));
    // @flow 发送下单通知 [to:NotifyService]
    await this.notifyService.send(req.userId, '订单已创建');
    return Result.ok();
  }
}
```

### 6. 不需要注解的方法

```typescript
// 简单 getter —— 不注解
get name(): string { return this._name; }

// 箭头函数单行委托 —— 不注解
const toVO = (order: Order): OrderVO => converter.toVO(order);

// 空构造器 —— 不注解
constructor() { this.status = OrderStatus.PENDING; }
```
