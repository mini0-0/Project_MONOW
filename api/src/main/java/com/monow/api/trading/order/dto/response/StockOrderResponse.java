package com.monow.api.trading.order.dto.response;

import com.monow.domain.order.entity.Order;
import com.monow.domain.order.entity.OrderStatus;
import com.monow.domain.order.entity.OrderType;

import java.math.BigDecimal;

public record StockOrderResponse(
        Long orderId,
        String stockCode,
        OrderType orderType,
        OrderStatus orderStatus,
        int quantity,
        BigDecimal orderPrice,
        BigDecimal totalAmount
) {
    public static StockOrderResponse from(Order order) {
        return new StockOrderResponse(
                order.getId(),
                order.getStock().getStockCode(),
                order.getOrderType(),
                order.getOrderStatus(),
                order.getQuantity(),
                order.getOrderPrice(),
                order.getTotalAmount()
        );
    }
}