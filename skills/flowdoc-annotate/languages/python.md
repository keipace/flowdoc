# Python FlowDoc 注解风格指南

## 注释语法

| 位置 | 语法 | 说明 |
|------|------|------|
| 文档注释（方法级） | `""" ... """` | Docstring，写在 `def` 下方第一行 |
| 行注释（方法体内） | `# @flow` | 单行注释，紧贴对应代码 |

## 引擎支持

⚠️ 规划中——暂不支持解析与图表渲染。

## 格式约定

- 使用三双引号 `""" ... """`，写在函数体第一行
- 每个标签独占一行，标签间不空行
- Docstring 与函数体第一行代码之间不留额外空行
- 所有标签值使用**简体中文**
- 行注释 `# @flow` 缩进到**所在代码层级**
- 行注释与对应代码之间不空行

标签顺序遵循 [ANNOTATIONS.md](../ANNOTATIONS.md) 中的通用约定。

## 注解风格限定

### 1. 行注释位置

内联步骤写在对应代码**紧上方**，不空行：

```python
# @flow 校验请求参数
validate_request(req)
# @flow 锁定库存 [to:StockService]
stock_service.lock(req.items)
```

### 2. 分支 (if/elif/else)

```python
# @flow.branch 判断支付方式
if req.pay_method == PayMethod.BALANCE:
    # @flow 校验账户余额 [to:AccountService]
    if not account_service.has_sufficient_balance(req.user_id, req.amount):
        raise DataException("账户余额不足")
elif req.pay_method in (PayMethod.CARD, PayMethod.THIRD_PARTY):
    # @flow 校验支付渠道 [to:PayChannelService]
    if not pay_channel_service.is_available(req.pay_method):
        raise ServiceException("支付渠道暂不可用")
    # @flow 校验支付限额
    limit_service.check(req.user_id, req.amount)
```

### 3. 循环 (for/while)

```python
# @flow.loop 遍历订单商品逐项预扣
for item in items:
    # @flow 检查库存 [to:StockDB]
    stock_repo.check(item.sku_id, item.qty)
    # @flow 预扣库存 [to:StockDB]
    stock_repo.reserve(item.sku_id, item.qty)
```

### 4. 异常捕获 (try-except)

```python
# @flow.catch 调用支付网关
try:
    # @flow 调用支付网关 [to:PayGateway]
    pay_gateway.charge(req)
except GatewayTimeoutException as e:
    # @flow 触发异步对账
    reconcile_service.schedule_async(req.trace_id)
    raise
finally:
    # @flow 记录支付日志 [to:AuditLog]
    audit_log.record(req)
```

### 5. 完整示例：Flask/FastAPI 入口方法

```python
# 路由处理函数 → layer = Controller
@router.post("/orders")
async def create_order(req: OrderRequest) -> Result:
    """
    @flow.id     order.create.v1
    @flow.summary 处理用户下单
    @flow.group  订单管理
    @flow.layer  Controller
    @flow.tag   事务, 外部依赖
    @flow.actor  User, OrderController, StockService, PayGateway, NotifyService
    @flow.error  DataException 参数校验失败或库存不足
    @flow.error  GatewayTimeoutException 支付网关超时
    @flow.note   步骤 2-3 在同一数据库事务内执行
    """
    # @flow.branch 判断支付方式
    match req.pay_method:
        case PayMethod.BALANCE:
            # @flow 校验账户余额 [to:AccountService]
            if not await account_service.has_sufficient_balance(req.user_id, req.amount):
                raise DataException("账户余额不足")
        case PayMethod.CARD | PayMethod.THIRD_PARTY:
            # @flow 校验支付渠道 [to:PayChannelService]
            if not await pay_channel_service.is_available(req.pay_method):
                raise ServiceException("支付渠道暂不可用")
            # @flow 校验支付限额
            await limit_service.check(req.user_id, req.amount)

    # @flow 调用支付网关 [to:PayGateway]
    await pay_gateway.charge(req)
    # @flow 持久化订单
    await order_repo.save(Order.from_request(req))
    # @flow 发送下单通知 [to:NotifyService]
    await notify_service.send(req.user_id, "订单已创建")
    return Result.ok()
```

### 6. 业务方法（Service）

```python
class StockService:
    # @flow 批量预扣等方法是 Service 层 → layer = Service
    def reserve_batch(self, items: list[OrderItem]) -> None:
        """
        @flow.id     stock.batch.reserve.v1
        @flow.summary 批量预扣商品库存
        @flow.layer  Service
        @flow.actor  StockService, StockDB
        @flow.error  InsufficientStockException 某商品库存不足，回滚已锁定的库存
        """
        # @flow.loop 遍历订单商品逐项预扣
        for item in items:
            # @flow 检查库存 [to:StockDB]
            self._stock_repo.check(item.sku_id, item.qty)
            # @flow 预扣库存 [to:StockDB]
            self._stock_repo.reserve(item.sku_id, item.qty)
```

### 7. 不需要注解的方法

```python
# 属性（property） —— 不注解
@property
def name(self) -> str:
    return self._name

# 单行委托 —— 不注解
def to_vo(self, order: Order) -> OrderVO:
    return self._converter.to_vo(order)

# Dunder 方法 —— 不注解（除非有复杂业务逻辑）
def __str__(self) -> str:
    return f"Order(id={self.id})"
```
