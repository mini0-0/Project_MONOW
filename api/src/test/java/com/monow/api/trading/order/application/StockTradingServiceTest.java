package com.monow.api.trading.order.application;

import com.monow.api.trading.order.dto.StockOrderPrice;
import com.monow.domain.order.entity.OrderType;
import com.monow.external.kis.type.CurrentPriceMarketType;
import com.monow.global.error.exception.BusinessException;
import com.monow.global.error.model.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class StockTradingServiceTest {

    private static final Long USER_ID = 2L;
    private static final String STOCK_CODE = "005930";
    private static final CurrentPriceMarketType MARKET_TYPE = CurrentPriceMarketType.KRX;
    private static final String IDEMPOTENCY_KEY = "order-request-001";

    @Mock
    private StockOrderPriceService stockOrderPriceService;

    @Mock
    private StockTradingTransactionService stockTradingTransactionService;

    @Mock
    private OrderIdempotencyService orderIdempotencyService;

    @InjectMocks
    private StockTradingService stockTradingService;

    @Nested
    @DisplayName("주식 매수")
    class BuyStock {

        /*
         * 테스트 시나리오
         * 멱등성 키 order-request-001로 삼성전자 5주 매수를 요청한다.
         *
         * 실행 흐름
         * 기존 주문이 없는 것을 확인하고 KRX 기준 주당 352,500원의 주문 가격을 조회한다.
         * 조회한 가격과 매수 요청 정보를 거래 처리 서비스에 전달한다.
         *
         * 검증 대상
         * 주문 가격 조회와 매수 거래 처리 서비스가 호출되는지 확인한다.
         * 사용자 ID, 종목 코드, 수량, 주문 가격, 멱등성 키가 정확히 전달되는지 검증한다.
         */
        @Test
        @DisplayName("[성공] - 정상적인 매수 요청 시 주문 가격 조회 후 거래 처리 호출")
        void GivenValidBuyOrder_WhenBuyStock_ThenDelegateTransaction() {
            // Given
            int quantity = 5;
            BigDecimal currentPrice = BigDecimal.valueOf(352_500);

            StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, currentPrice);

            given(orderIdempotencyService.findExistingOrder(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    OrderType.BUY,
                    IDEMPOTENCY_KEY
            )).willReturn(Optional.empty());

            given(stockOrderPriceService.getOrderPrice(STOCK_CODE))
                    .willReturn(orderPrice);

            // When
            stockTradingService.buyStock(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    IDEMPOTENCY_KEY
            );

            // Then
            verify(stockOrderPriceService).getOrderPrice(STOCK_CODE);

            verify(stockTradingTransactionService).buyStock(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    orderPrice,
                    IDEMPOTENCY_KEY
            );
        }

        /*
         * 테스트 시나리오
         * 삼성전자 매수 수량을 0주 또는 -1주로 입력한다.
         *
         * 실행 흐름
         * 매수 요청 시 주문 수량을 검증하고 잘못된 수량이면 예외를 발생시킨다.
         *
         * 검증 대상
         * 두 수량 모두 BusinessException이 발생한다.
         * 주문 가격 조회와 거래 처리 서비스는 호출되지 않는다.
         */
        @ParameterizedTest
        @ValueSource(ints = {0, -1})
        @DisplayName("[실패] - 주문 수량이 0 이하인 경우 예외 발생")
        void GivenInvalidQuantity_WhenBuyStock_ThenThrowException(int quantity) {
            // When & Then
            assertThatThrownBy(() ->
                    stockTradingService.buyStock(
                            USER_ID,
                            STOCK_CODE,
                            quantity,
                            IDEMPOTENCY_KEY
                    )
            ).isInstanceOf(BusinessException.class);

            verifyNoInteractions(
                    stockOrderPriceService,
                    stockTradingTransactionService
            );
        }

        /*
         * 테스트 시나리오
         * 기존 주문이 없는 상태에서 삼성전자 5주 매수를 요청하지만 주문 가격을 조회할 수 없다.
         *
         * 실행 흐름
         * 기존 주문이 없음을 확인한 후 주문 가격 조회 과정에서 예외를 발생시킨다.
         *
         * 검증 대상
         * REALTIME_STOCK_PRICE_NOT_FOUND 오류 코드의 BusinessException이 발생한다.
         * 주문 가격 조회 메서드는 호출되지만 거래 처리 서비스는 호출되지 않는다.
         */
        @Test
        @DisplayName("[실패] - 주문 가격 조회에 실패한 경우 거래 처리 미실행")
        void GivenOrderPriceLookupFailed_WhenBuyStock_ThenThrowException() {
            // Given
            int quantity = 5;

            given(orderIdempotencyService.findExistingOrder(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    OrderType.BUY,
                    IDEMPOTENCY_KEY
            )).willReturn(Optional.empty());

            given(stockOrderPriceService.getOrderPrice(STOCK_CODE))
                    .willThrow(new BusinessException(ErrorCode.REALTIME_STOCK_PRICE_NOT_FOUND));

            // When & Then
            assertThatThrownBy(() ->
                    stockTradingService.buyStock(
                            USER_ID,
                            STOCK_CODE,
                            quantity,
                            IDEMPOTENCY_KEY
                    )
            ).isInstanceOfSatisfying(BusinessException.class, exception ->
                            assertThat(exception.getErrorCode())
                                    .isEqualTo(ErrorCode.REALTIME_STOCK_PRICE_NOT_FOUND)
            );

            verify(stockOrderPriceService).getOrderPrice(STOCK_CODE);
            verifyNoInteractions(stockTradingTransactionService);
        }

    }

    @Nested
    @DisplayName("주식 매도")
    class SellStock {

        /*
         * 테스트 시나리오
         * 멱등성 키 order-request-001로 삼성전자 5주 매도를 요청한다.
         *
         * 실행 흐름
         * 기존 주문이 없는 것을 확인하고 KRX 기준 주당 322,500원의 주문 가격을 조회한다.
         * 조회한 가격과 매도 요청 정보를 거래 처리 서비스에 전달한다.
         *
         * 검증 대상
         * 주문 가격 조회와 매도 거래 처리 서비스가 호출되는지 확인한다.
         * 사용자 ID, 종목 코드, 수량, 주문 가격, 멱등성 키가 정확히 전달되는지 검증한다.
         */
        @Test
        @DisplayName("[성공] - 정상적인 매도 요청 시 주문 가격 조회 후 거래 처리 호출")
        void GivenValidSellOrder_WhenSellStock_ThenDelegateTransaction() {
            // Given
            int quantity = 5;
            BigDecimal currentPrice = BigDecimal.valueOf(322_500);

            StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, currentPrice);

            given(stockOrderPriceService.getOrderPrice(STOCK_CODE))
                    .willReturn(orderPrice);

            // When
            stockTradingService.sellStock(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    IDEMPOTENCY_KEY
            );

            // Then
            verify(stockOrderPriceService).getOrderPrice(STOCK_CODE);

            verify(stockTradingTransactionService).sellStock(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    orderPrice,
                    IDEMPOTENCY_KEY
            );
        }

        /*
         * 테스트 시나리오
         * 삼성전자 매도 수량을 0주 또는 -1주로 입력한다.
         *
         * 실행 흐름
         * 매도 요청 시 주문 수량을 검증하고 잘못된 수량이면 예외를 발생시킨다.
         *
         * 검증 대상
         * 두 수량 모두 BusinessException이 발생한다.
         * 주문 가격 조회와 거래 처리 서비스는 호출되지 않는다.
         */
        @ParameterizedTest
        @ValueSource(ints = {0, -1})
        @DisplayName("[실패] - 주문 수량이 0 이하인 경우 예외 발생")
        void GivenInvalidQuantity_WhenSellStock_ThenThrowException(int quantity) {
            // When & Then
            assertThatThrownBy(() ->
                    stockTradingService.sellStock(
                            USER_ID,
                            STOCK_CODE,
                            quantity,
                            IDEMPOTENCY_KEY
                    )
            ).isInstanceOf(BusinessException.class);

            verifyNoInteractions(
                    stockOrderPriceService,
                    stockTradingTransactionService
            );
        }

        /*
         * 테스트 시나리오
         * 기존 주문이 없는 상태에서 삼성전자 5주 매도를 요청하지만 주문 가격을 조회할 수 없다.
         *
         * 실행 흐름
         * 기존 주문이 없음을 확인한 후 주문 가격 조회 과정에서 예외를 발생시킨다.
         *
         * 검증 대상
         * REALTIME_STOCK_PRICE_NOT_FOUND 오류 코드의 BusinessException이 발생한다.
         * 주문 가격 조회 메서드는 호출되지만 거래 처리 서비스는 호출되지 않는다.
         */
        @Test
        @DisplayName("[실패] - 주문 가격 조회에 실패한 경우 거래 처리 미실행")
        void GivenOrderPriceLookupFailed_WhenSellStock_ThenThrowException() {
            // Given
            int quantity = 5;

            given(orderIdempotencyService.findExistingOrder(
                    USER_ID,
                    STOCK_CODE,
                    quantity,
                    OrderType.SELL,
                    IDEMPOTENCY_KEY
            )).willReturn(Optional.empty());

            given(stockOrderPriceService.getOrderPrice(STOCK_CODE))
                    .willThrow(new BusinessException(ErrorCode.REALTIME_STOCK_PRICE_NOT_FOUND));

            // When & Then
            assertThatThrownBy(() ->
                    stockTradingService.sellStock(
                            USER_ID,
                            STOCK_CODE,
                            quantity,
                            IDEMPOTENCY_KEY
                    )
            ).isInstanceOfSatisfying(BusinessException.class, exception ->
                    assertThat(exception.getErrorCode())
                            .isEqualTo(ErrorCode.REALTIME_STOCK_PRICE_NOT_FOUND)
            );

            verify(stockOrderPriceService).getOrderPrice(STOCK_CODE);
            verifyNoInteractions(stockTradingTransactionService);
        }
    }


}