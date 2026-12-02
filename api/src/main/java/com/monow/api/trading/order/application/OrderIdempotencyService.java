package com.monow.api.trading.order.application;

import com.monow.api.trading.order.dto.response.StockOrderResponse;
import com.monow.domain.order.entity.Order;
import com.monow.domain.order.entity.OrderType;
import com.monow.domain.order.repository.OrderRepository;
import com.monow.global.error.exception.BusinessException;
import com.monow.global.error.model.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class OrderIdempotencyService {

    private final OrderRepository orderRepository;

    @Transactional(readOnly = true)
    public Optional<StockOrderResponse> findExistingOrder(
            Long userId,
            String stockCode,
            int quantity,
            OrderType orderType,
            String idempotencyKey
    ) {
        return orderRepository.findByUser_IdAndIdempotencyKey(
                userId,
                idempotencyKey
        ).map(order -> {
            validateExistingOrder(order, stockCode, quantity, orderType);

            return StockOrderResponse.from(order);

        });
    }

    private void validateExistingOrder(
            Order order,
            String stockCode,
            int quantity,
            OrderType orderType
    ) {
        boolean differentType = order.getOrderType() != orderType;

        boolean differentStock = !order.getStock().getStockCode().equals(stockCode);

        boolean differentQuantity = order.getQuantity() != quantity;

        if (differentType || differentStock || differentQuantity) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_CONFLICT);
        }
    }

}
