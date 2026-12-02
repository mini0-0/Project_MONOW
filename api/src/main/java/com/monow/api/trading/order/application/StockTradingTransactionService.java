package com.monow.api.trading.order.application;

import com.monow.api.trading.order.dto.StockOrderPrice;
import com.monow.api.trading.order.dto.response.StockOrderResponse;
import com.monow.domain.account.entity.Account;
import com.monow.domain.account.repository.AccountRepository;
import com.monow.domain.holding.entity.Holding;
import com.monow.domain.holding.repository.HoldingRepository;
import com.monow.domain.order.entity.Order;
import com.monow.domain.order.entity.OrderMarketType;
import com.monow.domain.order.entity.OrderType;
import com.monow.domain.order.repository.OrderRepository;
import com.monow.domain.stock.entity.Stock;
import com.monow.domain.stock.repository.StockRepository;
import com.monow.domain.transaction.entity.TransactionHistory;
import com.monow.domain.transaction.repository.TransactionHistoryRepository;
import com.monow.domain.user.entity.User;
import com.monow.external.kis.type.CurrentPriceMarketType;
import com.monow.global.error.exception.BusinessException;
import com.monow.global.error.model.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class StockTradingTransactionService {

    private final AccountRepository accountRepository;

    private final StockRepository stockRepository;

    private final HoldingRepository holdingRepository;

    private final OrderRepository orderRepository;

    private final TransactionHistoryRepository transactionHistoryRepository;

    private final OrderIdempotencyService orderIdempotencyService;

    @Transactional
    public StockOrderResponse buyStock(
            Long userId,
            String stockCode,
            int quantity,
            StockOrderPrice orderPrice,
            String idempotencyKey
    ) {
        Account account = getAccount(userId);

        // 비관적 락 획득 후 멱등성 재검증
        Optional<StockOrderResponse> existingOrder = orderIdempotencyService.findExistingOrder(
                userId,
                stockCode,
                quantity,
                OrderType.BUY,
                idempotencyKey
        );

        if (existingOrder.isPresent()) {
            return existingOrder.get();
        }

        User user = account.getUser();
        Stock stock = getStock(stockCode);

        // StockTradingService에서 이미 조회한 Order 가격 사용
        CurrentPriceMarketType marketType = orderPrice.marketType();
        BigDecimal executionPrice = orderPrice.price();

        OrderMarketType orderMarketType = convertOrderMarketType(marketType);

        BigDecimal totalAmount = executionPrice.multiply(BigDecimal.valueOf(quantity));
        BigDecimal beforeBalance = account.getBalance();
        account.deductBalance(totalAmount);
        BigDecimal afterBalance = account.getBalance();

        Optional<Holding> existingHolding = holdingRepository.findByAccountAndStock(account, stock);

        if (existingHolding.isEmpty()) {
            Holding holding = Holding.createHolding(user, account, stock, quantity, totalAmount);

            holdingRepository.save(holding);
        } else {
            Holding holding = existingHolding.get();
            holding.buy(quantity, executionPrice);
        }


        LocalDateTime now = LocalDateTime.now();

        Order order = Order.createBuyOrder(user, account, stock, idempotencyKey, orderMarketType, quantity, executionPrice, totalAmount, now, now);
        Order savedOrder = orderRepository.save(order);

        String description = stock.getStockName() + " " + quantity + "주 매수";

        TransactionHistory transactionHistory = TransactionHistory.createBuyHistory(user, account, order, totalAmount, beforeBalance, afterBalance, description);
        transactionHistoryRepository.save(transactionHistory);

        return StockOrderResponse.from(savedOrder);

    }

    @Transactional
    public StockOrderResponse sellStock(
            Long userId,
            String stockCode,
            int quantity,
            StockOrderPrice orderPrice,
            String idempotencyKey
    ) {
        Account account = getAccount(userId);

        // 비관적 락 획득 후 멱등성 재검증
        Optional<StockOrderResponse> existingOrder = orderIdempotencyService.findExistingOrder(
                userId,
                stockCode,
                quantity,
                OrderType.SELL,
                idempotencyKey
        );

        if (existingOrder.isPresent()) {
            return existingOrder.get();
        }

        User user = account.getUser();
        Stock stock = getStock(stockCode);

        CurrentPriceMarketType marketType = orderPrice.marketType();
        BigDecimal executionPrice = orderPrice.price();

        OrderMarketType orderMarketType = convertOrderMarketType(marketType);

        Holding holding = holdingRepository.findByAccountAndStock(account, stock)
                .orElseThrow(() -> new BusinessException(ErrorCode.HOLDING_NOT_FOUND));

        BigDecimal totalAmount = executionPrice.multiply(BigDecimal.valueOf(quantity));
        BigDecimal beforeBalance = account.getBalance();

        holding.sell(quantity);
        account.addBalance(totalAmount);

        BigDecimal afterBalance = account.getBalance();

        LocalDateTime now = LocalDateTime.now();

        Order order = Order.createSellOrder(user, account, stock, idempotencyKey, orderMarketType, quantity, executionPrice, totalAmount, now, now);
        Order savedOrder = orderRepository.save(order);

        String description = stock.getStockName() + " " + quantity + "주 매도";

        TransactionHistory transactionHistory = TransactionHistory.createSellHistory(user, account, order, totalAmount, beforeBalance, afterBalance, description);
        transactionHistoryRepository.save(transactionHistory);

        return StockOrderResponse.from(savedOrder);

    }

    // 사용자 계좌 조회 및 비관적 락 획득
    private Account getAccount(Long userId) {
        return accountRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));

    }

    // 종목 조회
    private Stock getStock(String stockCode) {
        return stockRepository.findByStockCode(stockCode)
                .orElseThrow(() -> new BusinessException(ErrorCode.STOCK_NOT_FOUND));

    }

    private OrderMarketType convertOrderMarketType(
            CurrentPriceMarketType marketType
    ) {
        return switch (marketType) {
            case KRX -> OrderMarketType.KRX;
            case NXT -> OrderMarketType.NXT;
            case INTEGRATED -> OrderMarketType.INTEGRATED;
        };
    }
}
