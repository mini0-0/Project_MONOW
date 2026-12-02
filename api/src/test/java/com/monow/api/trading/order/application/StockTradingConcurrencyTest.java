package com.monow.api.trading.order.application;

import com.monow.api.trading.order.dto.StockOrderPrice;
import com.monow.domain.account.entity.Account;
import com.monow.domain.account.repository.AccountRepository;
import com.monow.domain.holding.entity.Holding;
import com.monow.domain.holding.repository.HoldingRepository;
import com.monow.domain.order.repository.OrderRepository;
import com.monow.domain.stock.entity.DomesticStockMarketType;
import com.monow.domain.stock.entity.Stock;
import com.monow.domain.stock.repository.StockRepository;
import com.monow.domain.transaction.repository.TransactionHistoryRepository;
import com.monow.domain.user.entity.User;
import com.monow.domain.user.repository.UserRepository;
import com.monow.external.kis.type.CurrentPriceMarketType;
import com.monow.global.error.exception.BusinessException;
import com.monow.global.error.model.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;


@Slf4j
@SpringBootTest
@ActiveProfiles("test")
public class StockTradingConcurrencyTest {

    private static final BigDecimal INITIAL_BALANCE = BigDecimal.valueOf(1_000_000);
    private static final String ACCOUNT_NUMBER = "MONOW260101123456";
    private static final String STOCK_CODE = "005930";
    private static final CurrentPriceMarketType MARKET_TYPE = CurrentPriceMarketType.KRX;
    private static final int THREAD_COUNT = 2;

    @Autowired
    private StockTradingTransactionService stockTradingTransactionService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private StockRepository stockRepository;

    @Autowired
    private HoldingRepository holdingRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private TransactionHistoryRepository transactionHistoryRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
     * 잔액 1,000,000원이고 삼성전자 1주를 보유한 계좌에 삼성전자 1주 매수 요청 두 건이 주당 700,000원으로 들어온다.
     *
     * 실행 흐름
     * 두 스레드에서 서로 다른 키로 같은 계좌의 매수를 시작하고 완료 후 DB 상태를 조회한다.
     *
     * 검증 대상
     * 1 건이 성공하고 1 건이 실패한다. 잔액은 300,000원, 보유 수량은 2주이며 주문과 거래 내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 동일 계좌 동시 매수 시 잔액을 초과하여 주문되지 않는다")
    void GivenSameAccount_WhenBuyStockConcurrently_ThenPreventOverPurchase() throws Exception {
        // Given
        BigDecimal currentPrice = BigDecimal.valueOf(700_000);

        int existingQuantity = 1;

        BigDecimal existingTotalPurchaseAmount = BigDecimal.valueOf(100_000);

        User savedUser = userRepository.save(createUser());
        Account savedAccount = accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));
        Stock savedStock = stockRepository.save(createStock());
        Holding holding = Holding.createHolding(savedUser, savedAccount, savedStock, existingQuantity, existingTotalPurchaseAmount);

        holdingRepository.save(holding);

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, currentPrice);

        ExecutorService executorService = Executors.newFixedThreadPool(THREAD_COUNT);

        CountDownLatch readyLatch = new CountDownLatch(THREAD_COUNT);
        CountDownLatch startLatch = new CountDownLatch(1);

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger failureCount = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();

        // When
        try {
            for (int i = 0; i < THREAD_COUNT; i++) {
                String idempotencyKey = "buy-order-" + i;

                Future<?> future = executorService.submit(() -> {
                    readyLatch.countDown();

                    try {
                        startLatch.await();
                        stockTradingTransactionService.buyStock(savedUser.getId(), STOCK_CODE, existingQuantity, orderPrice, idempotencyKey);
                        successCount.incrementAndGet();

                    } catch (BusinessException exception) {
                        failureCount.incrementAndGet();

                        log.info(
                                "동시 매수 실패 - thread={}, message={}",
                                Thread.currentThread().getName(),
                                exception.getMessage()
                        );
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(exception);
                    }

                    return null;
                });

                futures.add(future);
            }

            boolean allReady = readyLatch.await(5, TimeUnit.SECONDS);
            assertThat(allReady).isTrue();

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

        } finally {
            executorService.shutdown();
            executorService.awaitTermination(10, TimeUnit.SECONDS);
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

        assertThat(successCount.get()).isEqualTo(1);
        assertThat(failureCount.get()).isEqualTo(1);
        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(300_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(2);
        assertThat(orderCount).isEqualTo(1);
        assertThat(transactionHistoryCount).isEqualTo(1);

        log.info(
                "동시 매수 테스트 결과 - successCount={}, failureCount={}, finalBalance={}, finalQuantity={}, orderCount={}, transactionHistoryCount={}",
                successCount.get(),
                failureCount.get(),
                resultAccount.getBalance(),
                resultHolding.getQuantity(),
                orderCount,
                transactionHistoryCount
        );

    }

    /*
     * 테스트 시나리오
     * 잔액 1,000,000원이고 삼성전자 10주를 보유한 계좌에 주당 100,000원으로 7주씩 매도하는 요청 두 건이 들어온다.
     *
     * 실행 흐름
     * 두 스레드에서 같은 계좌의 매도를 동시에 시작하고 완료 후 DB 상태를 조회한다.
     *
     * 검증 대상
     * 1건이 성공하고 1건이 실패한다. 잔액은 1,700,000원, 보유 수량은 3주이며 주문과 거래 내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 동일 보유종목 동시 매도 시 보유 수량을 초과하여 주문되지 않는다")
    void GivenSameHolding_WhenSellStockConcurrently_ThenPreventOverSelling() throws Exception {
        // Given
        BigDecimal currentPrice = BigDecimal.valueOf(100_000);
        BigDecimal existingTotalPurchaseAmount = BigDecimal.valueOf(1_000_000);

        int existingQuantity = 10;
        int sellQuantity = 7;

        User savedUser = userRepository.save(createUser());
        Account savedAccount = accountRepository.save(createAccount(savedUser, INITIAL_BALANCE));
        Stock savedStock = stockRepository.save(createStock());

        Holding holding = Holding.createHolding(
                savedUser,
                savedAccount,
                savedStock,
                existingQuantity,
                existingTotalPurchaseAmount
        );

        holdingRepository.save(holding);

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, currentPrice);

        ExecutorService executorService = Executors.newFixedThreadPool(THREAD_COUNT);
        CountDownLatch readyLatch = new CountDownLatch(THREAD_COUNT);
        CountDownLatch startLatch = new CountDownLatch(1);

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger failureCount = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();

        // When
        try {
            for (int i= 0; i < THREAD_COUNT; i++) {
                String idempotencyKey = "sell-order-" + i;

                Future<?> future = executorService.submit(() -> {
                    readyLatch.countDown();

                    try {
                        startLatch.await();
                        stockTradingTransactionService.sellStock(savedUser.getId(), STOCK_CODE, sellQuantity, orderPrice, idempotencyKey);
                        successCount.incrementAndGet();

                    } catch (BusinessException exception) {
                        failureCount.incrementAndGet();

                        log.info(
                                "동시 매도 실패 - thread={}, message={}",
                                Thread.currentThread().getName(),
                                exception.getMessage()
                        );

                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(exception);

                    }

                    return null;

                });

                futures.add(future);

            }

            boolean allReady = readyLatch.await(5, TimeUnit.SECONDS);
            assertThat(allReady).isTrue();

            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

        } finally {
            executorService.shutdown();
            executorService.awaitTermination(10, TimeUnit.SECONDS);
        }

        // Then
        Account resultAccount = accountRepository.findByUserId(savedUser.getId()).orElseThrow();
        Stock resultStock = stockRepository.findByStockCode(STOCK_CODE).orElseThrow();
        Holding resultHolding = holdingRepository.findByAccountAndStock(resultAccount, resultStock).orElseThrow();

        long orderCount = orderRepository.count();
        long transactionHistoryCount = transactionHistoryRepository.count();

        assertThat(successCount.get()).isEqualTo(1);
        assertThat(failureCount.get()).isEqualTo(1);
        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_700_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(3);
        assertThat(orderCount).isEqualTo(1);
        assertThat(transactionHistoryCount).isEqualTo(1);

        log.info(
                "동시 매도 테스트 결과 - successCount={}, failureCount={}, finalBalance={}, finalQuantity={}, orderCount={}, transactionHistoryCount={}",
                successCount.get(),
                failureCount.get(),
                resultAccount.getBalance(),
                resultHolding.getQuantity(),
                orderCount,
                transactionHistoryCount
        );

    }


    /*
     * 테스트 시나리오
     * 잔액 2,000,000원인 계좌에 삼성전자 1주를 주당 700,000원에 매수하는 요청 10건이 서로 다른 키로 들어온다.
     *
     * 실행 흐름
     * 10개 작업을 동시에 시작하고 잔액 부족으로 실패한 주문과 성공한 주문을 집계한다.
     *
     * 검증 대상
     * 2건이 성공하고 8건이 잔액 부족으로 실패한다. 잔액은 600,000원, 보유 수량은 2주이며 주문과 거래 내역은 각각 2건이다.
     */
    @Test
    @DisplayName("[성공] - 서로 다른 주문 10건이 동시에 실행되어도 계좌 잔액의 정합성이 유지된다")
    void GivenDifferentKeys_WhenTenBuyRequestsConcurrently_ThenMaintainBalanceConsistency() throws Exception {
        // Given
        int threadCount = 10;
        int buyQuantity = 1;
        BigDecimal initialBalance = BigDecimal.valueOf(2_000_000);
        BigDecimal currentPrice = BigDecimal.valueOf(700_000);

        User savedUser = userRepository.save(createUser());
        accountRepository.save(createAccount(savedUser, initialBalance));
        stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, currentPrice);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        List<Future<Boolean>> futures = new ArrayList<>();

        int successCount = 0;
        int failureCount = 0;

        try {
            // When
            for (int i = 0; i < threadCount; i++) {
                String idempotencyKey = "order-request-00" + i;

                Callable<Boolean> buyTask = () -> {
                    readyLatch.countDown();

                    if (!startLatch.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("주문 시작 신호 대기 시간 초과");
                    }

                    try {
                        stockTradingTransactionService.buyStock(
                                savedUser.getId(),
                                STOCK_CODE,
                                buyQuantity,
                                orderPrice,
                                idempotencyKey
                                );

                        return true;

                    } catch (BusinessException exception) {
                        if (exception.getErrorCode() != ErrorCode.INSUFFICIENT_BALANCE) {
                            throw exception;
                        }

                        return false;
                    }
                };

                futures.add(executor.submit(buyTask));

            }

            assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();

            startLatch.countDown();

            for (Future<Boolean> future : futures) {
                boolean success = future.get(20, TimeUnit.SECONDS);

                if (success) {
                    successCount++;
                }
                else {
                    failureCount++;
                }

            }

        } finally {
            startLatch.countDown();
            executor.shutdown();

            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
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

        assertThat(successCount).isEqualTo(2);
        assertThat(failureCount).isEqualTo(8);
        assertThat(resultAccount.getBalance())
                .isEqualByComparingTo(BigDecimal.valueOf(600_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(2);
        assertThat(orderCount).isEqualTo(2);
        assertThat(transactionHistoryCount).isEqualTo(2);

    }


    /*
     * 테스트 시나리오
     * 잔액 2,000,000원인 계좌가 이미 잠긴 상태에서 삼성전자 1주를 주당 700,000원에 매수한다.
     *
     * 실행 흐름
     * 첫 번째 트랜잭션에서 Account Lock을 획득한 상태로 유지한다.
     * 다른 스레드에서 매수를 요청하고 PostgreSQL에서 Lock 대기 상태를 확인한 후 Lock을 해제한다.
     *
     * 검증 대상
     * 매수 요청이 계좌 락 해제 전까지 대기하는지 확인한다.
     * 처리 후 잔액은 1,300,000원, 보유 수량은 1주이며 주문과 거래 내역은 각각 1건이다.
     */
    @Test
    @DisplayName("[성공] - 동일 계좌의 동시 주문은 비관적 락 해제까지 대기한다")
    void GivenAccountLocked_WhenAnotherOrderAttemptsBuy_ThenWaitUntilLockReleased() throws Exception {
        // Given
        int buyQuantity = 1;
        BigDecimal initialBalance = BigDecimal.valueOf(2_000_000);
        BigDecimal currentPrice = BigDecimal.valueOf(700_000);

        User savedUser = userRepository.save(createUser());
        accountRepository.save(Account.createAccount(savedUser, ACCOUNT_NUMBER, initialBalance));
        stockRepository.save(createStock());

        StockOrderPrice orderPrice = new StockOrderPrice(MARKET_TYPE, currentPrice);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);

        CountDownLatch lockAcquiredLatch = new CountDownLatch(1);
        CountDownLatch releaseLockLatch = new CountDownLatch(1);
        CountDownLatch buyStartedLatch = new CountDownLatch(1);

        AtomicInteger blockerPid = new AtomicInteger();

        boolean lockWaitObserved = false;

        try {
            // When
            Future<?> futureA = executor.submit(() -> {
                transactionTemplate.executeWithoutResult(status -> {
                    accountRepository.findByUserIdForUpdate(savedUser.getId())
                            .orElseThrow();

                    int pid = ((Number) entityManager
                            .createNativeQuery("SELECT pg_backend_pid()")
                            .getSingleResult()).intValue();

                    blockerPid.set(pid);
                    lockAcquiredLatch.countDown();

                    try {
                        if (!releaseLockLatch.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("락 해제 신호 대기 시간 초과");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("락 대기 중 interrupt 발생", exception);
                    }

                });
            });

            assertThat(lockAcquiredLatch.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> futureB = executor.submit(() -> {
                buyStartedLatch.countDown();

                stockTradingTransactionService.buyStock(
                        savedUser.getId(),
                        STOCK_CODE,
                        buyQuantity,
                        orderPrice,
                        "lock-wait-test-key"
                );

            });

            String sql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock'
                      AND ? = ANY(pg_blocking_pids(pid))
                )
                """;

            for (int i = 0; i < 100; i++) {
                Boolean blocked = jdbcTemplate.queryForObject(
                        sql,
                        Boolean.class,
                        blockerPid.get()
                );

                if (Boolean.TRUE.equals(blocked)) {
                    lockWaitObserved = true;
                    break;
                }

                Thread.sleep(50);
            }

            assertThat(lockWaitObserved).isTrue();

            releaseLockLatch.countDown();

            futureA.get(10, TimeUnit.SECONDS);
            futureB.get(10, TimeUnit.SECONDS);


        } finally {
            releaseLockLatch.countDown();

            executor.shutdownNow();

            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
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

        assertThat(resultAccount.getBalance()).isEqualByComparingTo(BigDecimal.valueOf(1_300_000));
        assertThat(resultHolding.getQuantity()).isEqualTo(1);
        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(transactionHistoryRepository.count()).isEqualTo(1);

    }

    private User createUser() {
        return User.createUser(
                "test@test.com",
                "1234",
                "홍길동",
                "워렌버핏"
        );
    }

    private Account createAccount(
            User user,
            BigDecimal balance
    ) {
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
