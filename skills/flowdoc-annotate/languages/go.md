# Go FlowDoc 注解风格指南

## 注释语法

| 位置 | 语法 | 说明 |
|------|------|------|
| 文档注释（方法级） | `// ...` | Go 使用行级文档注释，写在函数签名上方，每行 `//` 开头 |
| 行注释（方法体内） | `// @flow` | 单行注释，紧贴对应代码 |

## 引擎支持

⚠️ 规划中——暂不支持解析与图表渲染。

## 格式约定

- 文档注释使用连续的行注释，每行 `//` 开头
- 每个标签独占一行，标签间不空行
- 文档注释与函数签名之间**不空行**（紧贴）
- 所有标签值使用**简体中文**
- 行注释 `// @flow` 缩进到**所在代码层级**
- 行注释与对应代码之间不空行

标签顺序遵循 [ANNOTATIONS.md](../ANNOTATIONS.md) 中的通用约定。

## 注解风格限定

### 1. 行注释位置

内联步骤写在对应代码**紧上方**，不空行：

```go
// @flow 校验请求参数
err := s.validateRequest(req)
// @flow 锁定库存 [to:StockService]
err = s.stockService.Lock(req.Items)
```

### 2. 分支 (if/switch)

```go
// @flow.branch 判断支付方式
switch req.PayMethod {
case PayMethodBalance:
    // @flow 校验账户余额 [to:AccountService]
    if !s.accountService.HasSufficientBalance(req.UserID, req.Amount) {
        return nil, errors.New("账户余额不足")
    }
case PayMethodCard, PayMethodThirdParty:
    // @flow 校验支付渠道 [to:PayChannelService]
    if !s.payChannelService.IsAvailable(req.PayMethod) {
        return nil, errors.New("支付渠道暂不可用")
    }
    // @flow 校验支付限额
    s.limitService.Check(req.UserID, req.Amount)
}
```

### 3. 循环 (for)

```go
// @flow.loop 遍历订单商品逐项预扣
for _, item := range items {
    // @flow 检查库存 [to:StockDB]
    s.stockRepo.Check(item.SkuID, item.Qty)
    // @flow 预扣库存 [to:StockDB]
    s.stockRepo.Reserve(item.SkuID, item.Qty)
}
```

### 4. 异常处理（错误返回）

```go
// @flow.catch 调用支付网关
result, err := s.payGateway.Charge(req)
if err != nil {
    if errors.Is(err, ErrGatewayTimeout) {
        // @flow 触发异步对账
        s.reconcileService.ScheduleAsync(req.TraceID)
    }
    return err
}
// @flow 更新账户余额
s.accountService.Debit(req.UserID, req.Amount)
```

对于简单的 `if err != nil { return err }` 直接返回，不需要 `// @flow.catch`。只有当错误处理包含**业务逻辑**（对账、补偿、重试等）时才标注。

### 5. 完整示例：HTTP Handler 入口方法

```go
// OrderHandler 处理 HTTP 路由 → layer = Handler
// @flow.id     order.create.v1
// @flow.summary 处理用户下单
// @flow.group  订单管理
// @flow.layer  Handler
// @flow.tag   事务, 外部依赖
// @flow.actor  User, OrderHandler, StockService, PayGateway, NotifyService
// @flow.error  DataException 参数校验失败或库存不足
// @flow.error  GatewayTimeoutException 支付网关超时
// @flow.note   步骤 2-3 在同一数据库事务内执行
func (h *OrderHandler) CreateOrder(w http.ResponseWriter, r *http.Request) {
    var req OrderRequest
    json.NewDecoder(r.Body).Decode(&req)

    // @flow.branch 判断支付方式
    switch req.PayMethod {
    case PayMethodBalance:
        // @flow 校验账户余额 [to:AccountService]
        if !h.accountService.HasSufficientBalance(req.UserID, req.Amount) {
            http.Error(w, "账户余额不足", http.StatusBadRequest)
            return
        }
    case PayMethodCard, PayMethodThirdParty:
        // @flow 校验支付渠道 [to:PayChannelService]
        if !h.payChannelService.IsAvailable(req.PayMethod) {
            http.Error(w, "支付渠道暂不可用", http.StatusServiceUnavailable)
            return
        }
        // @flow 校验支付限额
        h.limitService.Check(req.UserID, req.Amount)
    }

    // @flow 调用支付网关 [to:PayGateway]
    if err := h.payGateway.Charge(req); err != nil {
        http.Error(w, "支付失败", http.StatusInternalServerError)
        return
    }
    // @flow 持久化订单
    h.orderRepo.Save(Order{UserID: req.UserID, Amount: req.Amount})
    // @flow 发送下单通知 [to:NotifyService]
    h.notifyService.Send(req.UserID, "订单已创建")
    json.NewEncoder(w).Encode(Result{Ok: true})
}
```

### 6. 不需要注解的方法

```go
// 简单 Getter —— 不注解
func (o *Order) Name() string { return o.name }

// 单行委托 —— 不注解
func ToVO(order Order) OrderVO { return converter.ToVO(order) }

// String() 方法 —— 不注解
func (o *Order) String() string { return fmt.Sprintf("Order(id=%d)", o.ID) }
```
