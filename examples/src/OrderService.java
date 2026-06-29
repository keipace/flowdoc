package com.example;

/**
 * @flow.id class.order.service.v1
 * @flow.summary 订单服务，负责管理订单全生命周期
 * @flow.actor 用户, OrderService, InventoryService, OrderDB, MQ
 */
public class OrderService {

    /**
     * @flow.id order.create.v1
     * @flow.summary 处理用户下单，完成参数校验、库存锁定、订单持久化与事件发布
     * @flow.actor 用户, OrderService, InventoryService, OrderDB, MQ
     * @flow.step 1 校验请求参数与用户状态
     * @flow.step 2 调用 InventoryService 锁定库存
     * @flow.step 3 事务内持久化订单
     * @flow.step 4 发布 order.created 事件
     * @flow.input OrderRequest 包含商品ID、数量、用户ID
     * @flow.output Order 创建成功的订单对象
     * @flow.error InsufficientStockException -> 解锁库存，返回错误响应
     * @flow.error InvalidUserException -> 直接返回校验错误
     * @flow.note 步骤3和4在同一个事务内执行，MQ发布失败会触发本地补偿
     */
    public Order createOrder(OrderRequest req) {
        return null;
    }

    /**
     * @flow.id order.cancel.v1
     * @flow.summary 取消订单，释放库存并通知用户
     * @flow.actor 用户, OrderService, InventoryService, MQ
     * @flow.step 1 校验订单状态是否可取消
     * @flow.step 2 更新订单状态为已取消
     * @flow.step 3 释放已锁定的库存
     * @flow.step 4 发布 order.cancelled 事件
     * @flow.error OrderNotCancellableException -> 返回错误，订单状态不允许取消
     */
    public void cancelOrder(String orderId) {
    }
}
