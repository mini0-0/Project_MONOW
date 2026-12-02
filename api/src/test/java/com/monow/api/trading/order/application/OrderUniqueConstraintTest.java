package com.monow.api.trading.order.application;

import com.monow.domain.account.entity.Account;
import com.monow.domain.account.repository.AccountRepository;
import com.monow.domain.holding.repository.HoldingRepository;
import com.monow.domain.order.entity.Order;
import com.monow.domain.order.entity.OrderMarketType;
import com.monow.domain.order.repository.OrderRepository;
import com.monow.domain.stock.entity.DomesticStockMarketType;
import com.monow.domain.stock.entity.Stock;
import com.monow.domain.stock.repository.StockRepository;
import com.monow.domain.transaction.repository.TransactionHistoryRepository;
import com.monow.domain.user.entity.User;
import com.monow.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
public class OrderUniqueConstraintTest {

    private static final String ACCOUNT_NUMBER = "MONOW260101123456";
    private static final String STOCK_CODE = "005930";
    private static final String IDEMPOTENCY_KEY = "order-request-001";
    private static final BigDecimal INITIAL_BALANCE = BigDecimal.valueOf(2_000_000);
    private static final BigDecimal CURRENT_PRICE = BigDecimal.valueOf(700_000);
    private static final int BUY_QUANTITY = 1;
    private static final OrderMarketType ORDER_MARKET_TYPE = OrderMarketType.INTEGRATED;
    private static final LocalDateTime ORDERED_AT = LocalDateTime.of(2026, 12, 1, 9, 0, 16);


    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private StockRepository stockRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private HoldingRepository holdingRepository;

    @Autowired
    private TransactionHistoryRepository transactionHistoryRepository;

    @BeforeEach
    void setUp() {
        transactionHistoryRepository.deleteAll();
        orderRepository.deleteAll();
        holdingRepository.deleteAll();
        accountRepository.deleteAll();
        stockRepository.deleteAll();
        userRepository.deleteAll();
    }

    /*
     * 테스트 시나리오
     * 같은 사용자의 삼성전자 1주 매수 주문 두 건이 주당 700,000원과 같은 멱등성 키를 사용한다.
     *
     * 실행 흐름
     * 첫 주문을 저장한 뒤 두 번째 주문을 저장하고 즉시 DB에 반영을 시도한다.
     *
     * 검증 대상
     * 두 번째 저장에서 DataIntegrityViolationException이 발생하고 주문은 1건만 남는다.
     */
    @Test
    @DisplayName("[실패] - 동일 사용자와 동일 멱등성 키의 주문은 중복 저장할 수 없다")
    void GivenSameUserAndKey_WhenSaveDuplicateOrders_ThenRejectDuplicate() {
        // Given
        User savedUser = userRepository.save(createUser());
        Account savedAccount = accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));

        Stock savedStock = stockRepository.save(createStock());

        Order orderA = Order.createBuyOrder(
                savedUser,
                savedAccount,
                savedStock,
                IDEMPOTENCY_KEY,
                ORDER_MARKET_TYPE,
                BUY_QUANTITY,
                CURRENT_PRICE,
                CURRENT_PRICE,
                ORDERED_AT,
                ORDERED_AT
                );

        Order orderB = Order.createBuyOrder(
                savedUser,
                savedAccount,
                savedStock,
                IDEMPOTENCY_KEY,
                ORDER_MARKET_TYPE,
                BUY_QUANTITY,
                CURRENT_PRICE,
                CURRENT_PRICE,
                ORDERED_AT,
                ORDERED_AT
                );

        // When
        orderRepository.saveAndFlush(orderA);

        // Then
        assertThatThrownBy(() -> orderRepository.saveAndFlush(orderB))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(orderRepository.count()).isEqualTo(1);

    }

    /*
     * 테스트 시나리오
     * 사용자1과 사용자2가 같은 멱등성 키로 삼성전자 1주를 주당 700,000원에 매수하는 주문을 각각 저장한다.
     *
     * 실행 흐름
     * 두 주문을 저장하고 각 사용자의 ID와 멱등성 키로 주문을 조회한다.
     *
     * 검증 대상
     * 두 사용자 모두 각자의 주문을 조회할 수 있고 전체 주문은 2건이다.
     */
    @Test
    @DisplayName("[성공] - 서로 다른 사용자는 동일 멱등성 키로 주문을 저장할 수 있다")
    void GivenDifferentUsersSameKey_WhenSaveOrders_ThenSaveBoth() {
        // Given
        String accountNumberA = "MONOW260101123456";
        String accountNumberB = "MONOW260101789012";

        User userA = User.createUser(
                "testA@test.com",
                "1234",
                "홍길동A",
                "워렌버핏A"
        );
        User userB = User.createUser(
                "testB@test.com",
                "1234",
                "홍길동B",
                "워렌버핏B"
        );

        User savedUserA = userRepository.save(userA);
        User savedUserB = userRepository.save(userB);

        Account savedAccountA = accountRepository.save(Account.createAccount(savedUserA,accountNumberA, INITIAL_BALANCE));
        Account savedAccountB = accountRepository.save(Account.createAccount(savedUserB,accountNumberB, INITIAL_BALANCE));

        Stock savedStock = stockRepository.save(createStock());

        Order orderA = Order.createBuyOrder(
                savedUserA,
                savedAccountA,
                savedStock,
                IDEMPOTENCY_KEY,
                ORDER_MARKET_TYPE,
                BUY_QUANTITY,
                CURRENT_PRICE,
                CURRENT_PRICE,
                ORDERED_AT,
                ORDERED_AT
        );

        Order orderB = Order.createBuyOrder(
                savedUserB,
                savedAccountB,
                savedStock,
                IDEMPOTENCY_KEY,
                ORDER_MARKET_TYPE,
                BUY_QUANTITY,
                CURRENT_PRICE,
                CURRENT_PRICE,
                ORDERED_AT,
                ORDERED_AT
        );

        // When
        orderRepository.saveAndFlush(orderA);
        orderRepository.saveAndFlush(orderB);

        // Then
        assertThat(orderRepository.findByUser_IdAndIdempotencyKey(
                savedUserA.getId(), IDEMPOTENCY_KEY
        )).isPresent();

        assertThat(orderRepository.findByUser_IdAndIdempotencyKey(
                savedUserB.getId(), IDEMPOTENCY_KEY
        )).isPresent();

        assertThat(orderRepository.count()).isEqualTo(2);

    }

    private User createUser() {
        return User.createUser(
                "test@test.com",
                "1234",
                "홍길동",
                "워렌버핏"
        );
    }

    private Account createAccount(User user, BigDecimal balance) {
        return Account.createAccount(
                user,
                ACCOUNT_NUMBER,
                balance
        );
    }

    private Stock createStock() {
        return Stock.createStock(
                "00000A005930",
                "KR7005930003",
                STOCK_CODE,
                "삼성전자보통주",
                "삼성전자",
                DomesticStockMarketType.KOSPI,
                "300",
                "101010",
                "주권",
                "1010",
                "주식",
                true,
                true
        );
    }

}
