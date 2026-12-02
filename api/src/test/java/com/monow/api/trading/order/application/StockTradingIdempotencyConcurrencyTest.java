package com.monow.api.trading.order.application;

import com.monow.api.trading.order.dto.StockOrderPrice;
import com.monow.domain.account.entity.Account;
import com.monow.domain.account.repository.AccountRepository;
import com.monow.domain.holding.entity.Holding;
import com.monow.domain.holding.repository.HoldingRepository;
import com.monow.domain.order.entity.OrderMarketType;
import com.monow.domain.order.repository.OrderRepository;
import com.monow.domain.stock.entity.DomesticStockMarketType;
import com.monow.domain.stock.entity.Stock;
import com.monow.domain.stock.repository.StockRepository;
import com.monow.domain.transaction.repository.TransactionHistoryRepository;
import com.monow.domain.user.entity.User;
import com.monow.domain.user.repository.UserRepository;
import com.monow.external.kis.type.CurrentPriceMarketType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;


@SpringBootTest
@ActiveProfiles("test")
public class StockTradingIdempotencyConcurrencyTest {

    private static final String ACCOUNT_NUMBER = "MONOW260101123456";
    private static final String STOCK_CODE = "005930";
    private static final String IDEMPOTENCY_KEY = "order-request-001";
    private static final BigDecimal INITIAL_BALANCE = BigDecimal.valueOf(2_000_000);
    private static final BigDecimal CURRENT_PRICE = BigDecimal.valueOf(700_000);
    private static final int BUY_QUANTITY = 1;
    private static final OrderMarketType ORDER_MARKET_TYPE = OrderMarketType.INTEGRATED;
    private static final CurrentPriceMarketType MARKET_TYPE = CurrentPriceMarketType.KRX;

    @Autowired
    private StockTradingTransactionService stockTradingTransactionService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private StockRepository stockRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private HoldingRepository holdingRepository;

    @Autowired
    private TransactionHistoryRepository transactionHistoryRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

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
     * 잔액 2,000,000원인 계좌에 삼성전자 1주(주당 700,000원)를 동일한 멱등성 키로 두 번 동시에 매수 요청한다.
     *
     * 실행 흐름
     * 두 스레드가 준비되면 동일한 멱등성 키로 매수 요청을 시작한다.
     * 모든 요청이 완료된 후 DB에 저장된 결과를 확인한다.
     *
     * 검증 대상
     * 매수는 한 번만 처리되어 최종 잔액은 1,300,000원, 보유 수량은 1주다.
     * 주문과 거래내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 동일 멱등성 키의 동시 매수 요청은 한 번만 처리된다")
    void GivenSameIdempotencyKey_WhenBuyStockConcurrently_ThenProcessOnlyOnce() throws Exception {
        // Given
        User savedUser = userRepository.save(createUser());
        accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));
        stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, CURRENT_PRICE);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            // When
            Callable<Void> buyTask = () -> {
                readyLatch.countDown();

                if (!startLatch.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("주문 시작 신호 대기 시간 초과");

                }

                stockTradingTransactionService.buyStock(savedUser.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);

                return null;
            };

            Future<Void> futureA = executor.submit(buyTask);
            Future<Void> futureB = executor.submit(buyTask);

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();

            startLatch.countDown();
            futureA.get(10, TimeUnit.SECONDS);
            futureB.get(10, TimeUnit.SECONDS);

        } finally {
            startLatch.countDown();
            executor.shutdownNow();
        }

        // Then
        Account resultAccount = accountRepository.findByUserId(savedUser.getId())
                .orElseThrow();
        Stock resultStock = stockRepository.findByStockCode(STOCK_CODE)
                .orElseThrow();
        Holding resultHolding = holdingRepository.findByAccountAndStock(resultAccount, resultStock)
                .orElseThrow();

        long orderCount = orderRepository.count();
        long transactionHistoryCount = transactionHistoryRepository.count();

        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(1);
        assertThat(orderCount).isEqualTo(1);
        assertThat(transactionHistoryCount).isEqualTo(1);

    }

    /*
     * 테스트 시나리오
     * 잔액 2,000,000원인 계좌에 삼성전자 1주(주당 700,000원)를 동일한 멱등성 키로 10번 동시에 매수 요청한다.
     *
     * 실행 흐름
     * 10개의 스레드가 준비되면 동일한 멱등성 키로 매수 요청을 시작한다.
     * 모든 요청이 완료된 후 DB에 저장된 결과를 확인한다.
     *
     * 검증 대상
     * 10건의 매수 요청 중 한 건만 처리되어 최종 잔액은 1,300,000원, 보유 수량은 1주다.
     * 주문과 거래내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 동일 멱등성 키의 동시 매수 요청 10건은 한 번만 처리된다")
    void GivenSameKey_WhenTenBuyRequestsConcurrently_ThenProcessOnlyOnce() throws Exception {
        // Given
        int threadCount = 10;

        User savedUser = userRepository.save(createUser());
        accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));
        stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, CURRENT_PRICE);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        List<Future<Void>> futures = new ArrayList<>();

        try {
            // When
            Callable<Void> buyTask = () -> {
                readyLatch.countDown();

                if (!startLatch.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("주문 시작 신호 대기 시간 초과");
                }

                stockTradingTransactionService.buyStock(
                        savedUser.getId(),
                        STOCK_CODE,
                        BUY_QUANTITY,
                        orderPrice,
                        IDEMPOTENCY_KEY
                );

                return null;
            };

            for (int i = 0; i < threadCount; i++) {
                futures.add(executor.submit(buyTask));
            }

            assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();

            startLatch.countDown();

            for (Future<Void> future : futures) {
                future.get(20, TimeUnit.SECONDS);

            }

        } finally {
            startLatch.countDown();
            executor.shutdownNow();

            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }

        }

        // Then
        Account resultAccount = accountRepository.findByUserId(savedUser.getId())
                .orElseThrow();

        Stock resultStock = stockRepository.findByStockCode(STOCK_CODE)
                .orElseThrow();

        Holding resultHolding = holdingRepository
                .findByAccountAndStock(resultAccount, resultStock)
                .orElseThrow();

        long orderCount = orderRepository.count();
        long transactionHistoryCount = transactionHistoryRepository.count();

        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(1);
        assertThat(orderCount).isEqualTo(1);
        assertThat(transactionHistoryCount).isEqualTo(1);

    }


    /*
     * 테스트 시나리오
     * 잔액 2,000,000원인 계좌에 삼성전자 1주(주당 700,000원)를 동일한 멱등성 키로 두 번 매수 요청한다.
     *
     * 실행 흐름
     * 첫 번째 매수를 처리한 트랜잭션을 Commit 전 상태로 유지한다.
     * 두 번째 매수 요청을 시작한 후 첫 번째 트랜잭션의 Commit을 허용한다.
     *
     * 검증 대상
     * 두 요청 중 매수는 한 번만 반영되어 최종 잔액은 1,300,000원, 보유 수량은 1주다.
     * 주문과 거래내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 계좌 락 경합 시 동일 멱등성 키의 주문은 한 번만 처리된다")
    void GivenAccountLockContention_WhenSameKeyBuyRequests_ThenProcessOnlyOnce() throws Exception {
        // Given
        User savedUser = userRepository.save(createUser());
        accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));
        stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, CURRENT_PRICE);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

        // Thread A가 매수 로직을 완료했는지 알려주는 신호
        CountDownLatch orderProcessedLatch = new CountDownLatch(1);
        // Thread A가 트랜잭션을 종료해도 되는지 알려주는 신호
        CountDownLatch allowCommitLatch  = new CountDownLatch(1);
        // Thread B가 주문 실행을 시도했는지 알려주는 신호
        CountDownLatch orderStartedLatch = new CountDownLatch(1);

        try {
            // When
            Future<?> futureA = executor.submit(()-> {
                transactionTemplate.executeWithoutResult(status -> {
                    stockTradingTransactionService.buyStock(savedUser.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);

                    // 매수 처리 완료 후 트랜잭션을 유지
                    orderProcessedLatch.countDown();
                    try {
                        if (!allowCommitLatch.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("주문 시작 신호 대기 시간 초과");

                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("커밋 대기 중 Interrupt 발생", exception);
                    }

                });
            });

            // Thread A의 매수 처리 완료 확인
            assertThat(orderProcessedLatch.await(10, TimeUnit.SECONDS)).isTrue();

            Future<?> futureB = executor.submit(() -> {
                orderStartedLatch.countDown();

                stockTradingTransactionService.buyStock(savedUser.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);

            });

            // Thread B의 주문 호출 시작 확인
            assertThat(orderStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();

            // Thread A의 트랜잭션 커밋 허용
            allowCommitLatch.countDown();

            futureA.get(20, TimeUnit.SECONDS);
            futureB.get(20, TimeUnit.SECONDS);

        } finally {
            allowCommitLatch.countDown();
            executor.shutdownNow();

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        // Then
        Account resultAccount = accountRepository.findByUserId(savedUser.getId())
                .orElseThrow();
        Stock resultStock = stockRepository.findByStockCode(STOCK_CODE)
                .orElseThrow();
        Holding resultHolding = holdingRepository.findByAccountAndStock(resultAccount, resultStock)
                .orElseThrow();

        long orderCount = orderRepository.count();
        long transactionHistoryCount = transactionHistoryRepository.count();

        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(1);
        assertThat(orderCount).isEqualTo(1);
        assertThat(transactionHistoryCount).isEqualTo(1);

    }


    /*
     * 테스트 시나리오
     * 잔액 2,000,000원인 계좌에 삼성전자 1주(주당 700,000원)를 동일한 멱등성 키로 두 번 매수 요청한다.
     *
     * 실행 흐름
     * 첫 번째 매수를 처리한 트랜잭션을 유지한 상태에서 두 번째 매수 요청을 시작한다.
     * 이후 첫 번째 트랜잭션을 Rollback하여 두 번째 요청이 처리되도록 한다.
     *
     * 검증 대상
     * 첫 번째 주문은 Rollback되고 두 번째 주문만 정상 처리된다.
     * 최종 잔액은 1,300,000원, 보유 수량은 1주이며 주문과 거래내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 첫 주문이 Rollback되면 동일 키의 대기 중인 주문은 정상 처리된다")
    void GivenFirstOrderRollback_WhenSameKeyBuyRequests_ThenSecondOrderSucceeds() throws Exception {
        // Given
        User savedUser = userRepository.save(createUser());
        accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));
        stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, CURRENT_PRICE);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

        // Thread A의 매수 처리 완료 신호
        CountDownLatch orderProcessedLatch = new CountDownLatch(1);

        // Thread A의 Rollback 허용 신호
        CountDownLatch allowRollbackLatch = new CountDownLatch(1);

        // Thread B의 주문 호출 시작 신호
        CountDownLatch orderStartedLatch = new CountDownLatch(1);

        try {
            // When
            // Thread A
            Future<?> futureA = executor.submit(() -> {
                transactionTemplate.executeWithoutResult(status -> {
                    stockTradingTransactionService.buyStock(savedUser.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);

                    // Thread A의 매수 처리 완료
                    orderProcessedLatch.countDown();

                    // Rollback 허용 신호 대기
                    try {
                        if (!allowRollbackLatch.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("주문 시작 신호 대기 시간 초과");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("콜백 대기 중 Interrupt 발생", exception);
                    }

                    status.setRollbackOnly();

                });
            });

            // Thread A의 매수 처리 완료 확인
            assertThat(orderProcessedLatch.await(10, TimeUnit.SECONDS)).isTrue();

            // Thread B
            Future<?> futureB = executor.submit(() -> {
                orderStartedLatch.countDown();

                stockTradingTransactionService.buyStock(savedUser.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);

            });

            // Thread B의 주문 호출 시작 확인
            assertThat(orderStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();

            // Thread A의 Rollback 허용
            allowRollbackLatch.countDown();

            // 두 작업의 완료 및 예외 확인
            futureA.get(20, TimeUnit.SECONDS);
            futureB.get(20, TimeUnit.SECONDS);

        } finally {
            allowRollbackLatch.countDown();

            executor.shutdown();

            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }

        }

        // Then
        Account resultAccount = accountRepository.findByUserId(savedUser.getId())
                .orElseThrow();

        Stock resultStock = stockRepository.findByStockCode(STOCK_CODE)
                .orElseThrow();

        Holding resultHolding = holdingRepository.findByAccountAndStock(resultAccount, resultStock)
                .orElseThrow();

        long orderCount = orderRepository.count();
        long transactionHistoryCount = transactionHistoryRepository.count();

        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(1);
        assertThat(orderCount).isEqualTo(1);
        assertThat(transactionHistoryCount).isEqualTo(1);

    }


    /*
     * 테스트 시나리오
     * 각각 잔액 2,000,000원인 두 사용자가 동일한 멱등성 키로 삼성전자 1주(주당 700,000원)를 매수 요청한다.
     *
     * 실행 흐름
     * 첫 번째 사용자의 매수를 처리한 후 두 번째 사용자가 동일한 멱등성 키로 매수를 요청한다.
     *
     * 검증 대상
     * 두 사용자의 주문이 각각 처리되어 최종 잔액은 계좌별로 1,300,000원이다.
     * 전체 주문과 거래내역은 각각 2건이다.
     */
    @Test
    @DisplayName("[성공] - 서로 다른 사용자의 동일 멱등성 키 주문은 각각 처리된다")
    void GivenDifferentUsersSameIdempotencyKey_WhenBuyStock_ThenProcessBothOrders() {
        // Given
        String accountNumberA = "MONOW260101123456";
        String accountNumberB = "MONOW260101078912";


        User userA = User.createUser(
                "testA@test.com",
                "1234",
                "홍길동A",
                "워렌버핏A");

        User userB = User.createUser(
                "testB@test.com",
                "1234",
                "홍길동B",
                "워렌버핏B");

        User savedUserA = userRepository.save(userA);
        User savedUserB = userRepository.save(userB);

        Account accountA = Account.createAccount(savedUserA, accountNumberA, INITIAL_BALANCE);
        Account accountB = Account.createAccount(savedUserB, accountNumberB, INITIAL_BALANCE);

        accountRepository.save(accountA);
        accountRepository.save(accountB);

        Stock savedStock = stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, CURRENT_PRICE);

        // When
        stockTradingTransactionService.buyStock(savedUserA.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);
        stockTradingTransactionService.buyStock(savedUserB.getId(), STOCK_CODE, BUY_QUANTITY, orderPrice, IDEMPOTENCY_KEY);

        // Then
        Account resultAccountA = accountRepository.findByUserId(savedUserA.getId())
                .orElseThrow();

        Holding resultHoldingA = holdingRepository.findByAccountAndStock(resultAccountA, savedStock)
                .orElseThrow();

        Account resultAccountB = accountRepository.findByUserId(savedUserB.getId())
                .orElseThrow();

        Holding resultHoldingB = holdingRepository.findByAccountAndStock(resultAccountB, savedStock)
                .orElseThrow();

        assertThat(resultAccountA.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));
        assertThat(resultAccountB.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));

        long orderCount = orderRepository.count();
        long transactionHistoryCount = transactionHistoryRepository.count();

        assertThat(orderCount).isEqualTo(2);
        assertThat(transactionHistoryCount).isEqualTo(2);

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
