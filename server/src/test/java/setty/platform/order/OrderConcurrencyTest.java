package setty.platform.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import javax.sql.DataSource;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import setty.global.exception.BusinessException;
import setty.global.exception.ErrorCode;
import setty.platform.listing.storage.ListingImageStorage;
import setty.platform.member.domain.Member;
import setty.platform.member.repository.MemberRepository;
import setty.platform.member.service.MemberWithdrawalService;
import setty.platform.order.controller.dto.OrderCreateRequest;
import setty.platform.order.domain.Order;
import setty.platform.order.service.OrderService;
import setty.platform.order.service.PendingOrderExpirationService;
import setty.support.MySqlIntegrationTestSupport;

@SpringBootTest(properties = "spring.jpa.properties.hibernate.session_factory.statement_inspector="
        + "setty.platform.order.OrderConcurrencyTest$StatementGate")
class OrderConcurrencyTest extends MySqlIntegrationTestSupport {

    private static final long SELLER_ID = 101L;
    private static final long FIRST_BUYER_ID = 202L;
    private static final long SECOND_BUYER_ID = 303L;
    private static final long LISTING_ID = 11L;
    private static final long OTHER_LISTING_ID = 12L;

    @Autowired
    private OrderService orderService;

    @Autowired
    private MemberRepository memberRepository;

    @Autowired
    private MemberWithdrawalService memberWithdrawalService;

    @Autowired
    private PendingOrderExpirationService pendingOrderExpirationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @MockitoBean
    private ListingImageStorage listingImageStorage;

    @BeforeEach
    void setUp() {
        cleanUp();
        insertMember(SELLER_ID);
        insertMember(FIRST_BUYER_ID);
        insertMember(SECOND_BUYER_ID);
        insertListing(LISTING_ID, SELLER_ID);
    }

    @AfterEach
    void cleanUp() {
        StatementGate.beforeListingLock = null;
        StatementGate.beforeOrderInsert = null;
        StatementGate.orderInserts.set(0);
        jdbcTemplate.update("DELETE FROM EVENT_PUBLICATION");
        jdbcTemplate.update("DELETE FROM delivery");
        jdbcTemplate.update("DELETE FROM orders");
        jdbcTemplate.update("DELETE FROM listing_images");
        jdbcTemplate.update("DELETE FROM listings");
        jdbcTemplate.update("DELETE FROM members");
    }

    @Test
    void 같은_매물에_동시에_주문하면_한_건만_성공한다() throws InterruptedException {
        final Member firstBuyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();
        final Member secondBuyer = memberRepository.findById(SECOND_BUYER_ID).orElseThrow();

        final CountDownLatch ready = new CountDownLatch(2);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);
        final List<Object> results = new CopyOnWriteArrayList<>();

        final ExecutorService executor = Executors.newFixedThreadPool(2);
        for (final Member buyer : List.of(firstBuyer, secondBuyer)) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    results.add(orderService.pending(new OrderCreateRequest(LISTING_ID), buyer));
                } catch (final Exception e) {
                    results.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        final boolean finished = done.await(10, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(finished).isTrue();

        final List<Object> successes = results.stream()
                .filter(result -> !(result instanceof Exception))
                .toList();
        final List<Exception> failures = results.stream()
                .filter(Exception.class::isInstance)
                .map(Exception.class::cast)
                .toList();

        assertThat(successes).hasSize(1);
        assertThat(failures).hasSize(1);
        assertThat(failures.get(0))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ALREADY_ORDERED);

        final Integer orderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE listing_id = ?", Integer.class, LISTING_ID);
        assertThat(orderCount).isEqualTo(1);
    }

    @Test
    void 서로_다른_매물의_주문이_동시에_INSERT해도_교착_없이_모두_성공한다() throws InterruptedException {
        insertListing(OTHER_LISTING_ID, SELLER_ID);
        final Member firstBuyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();
        final Member secondBuyer = memberRepository.findById(SECOND_BUYER_ID).orElseThrow();
        // 두 요청이 모두 INSERT 직전까지 온 뒤 함께 진행한다. 그전에 빈 구간을 잠갔다면 서로의 INSERT를 막는다.
        StatementGate.beforeOrderInsert = new CountDownLatch(2);

        final List<Object> results = runTogether(
                () -> orderService.pending(new OrderCreateRequest(LISTING_ID), firstBuyer),
                () -> orderService.pending(new OrderCreateRequest(OTHER_LISTING_ID), secondBuyer));

        assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(Order.class));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(2);
        // 교착해도 다시 시도해 성공하므로 INSERT 횟수로 교착이 없었는지 확인한다.
        assertThat(StatementGate.orderInserts).hasValue(2);
    }

    @Test
    void 만료된_주문이_있던_매물_여덟_건에_재주문이_동시에_들어와도_모두_생성한다() throws InterruptedException {
        final List<Long> listingIds = LongStream.rangeClosed(21, 28).boxed().toList();
        final List<Long> buyerIds = LongStream.rangeClosed(401, 408).boxed().toList();
        listingIds.forEach(listingId -> insertListing(listingId, SELLER_ID));
        buyerIds.forEach(this::insertMember);
        final List<Member> buyers = memberRepository.findAllById(buyerIds);

        // 만료로 지워진 유니크 인덱스 레코드가 남아 있을 때만 가끔 교착하므로 만료와 재주문을 되풀이한다.
        for (int round = 0; round < 100; round++) {
            final List<Callable<Object>> orders = new ArrayList<>();
            for (int i = 0; i < listingIds.size(); i++) {
                final OrderCreateRequest request = new OrderCreateRequest(listingIds.get(i));
                final Member buyer = buyers.get((i + round) % buyers.size());
                orders.add(() -> orderService.pending(request, buyer));
            }
            StatementGate.beforeOrderInsert = new CountDownLatch(orders.size());

            final List<Object> results = runTogether(orders);

            assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(Order.class));
            final List<Long> pendingIds = jdbcTemplate.queryForList(
                    "SELECT id FROM orders WHERE order_status = 'PENDING'", Long.class);
            assertThat(pendingIds).hasSize(listingIds.size());
            assertThat(pendingOrderExpirationService.expireBatch(pendingIds, Instant.now().plusSeconds(3600)))
                    .isEqualTo(listingIds.size());
        }
    }

    @Test
    void 주문이_교착으로_되돌려지면_다시_시도해_한_건만_생성한다() throws Exception {
        final Member buyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();
        final CountDownLatch gate = new CountDownLatch(2);
        StatementGate.beforeListingLock = gate;

        final CompletableFuture<Object> order;
        try (Connection other = dataSource.getConnection(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            // MySQL은 변경이 적은 쪽을 되돌리므로 상대 트랜잭션이 먼저 여러 행을 바꿔 주문이 되돌려지게 한다.
            statement.executeUpdate("UPDATE members SET address = '다른 주소' WHERE id IN (101, 303)");
            statement.executeQuery("SELECT id FROM listings WHERE id = 11 FOR UPDATE");
            order = CompletableFuture.supplyAsync(() -> {
                try {
                    return orderService.pending(new OrderCreateRequest(LISTING_ID), buyer);
                } catch (final RuntimeException e) {
                    return e;
                }
            });
            // 주문이 구매자 행을 잠그고 매물 행을 기다릴 때 구매자 행을 요구해 서로 기다리게 한다.
            StatementGate.meet(gate);
            statement.executeUpdate("UPDATE members SET address = '다른 주소' WHERE id = 202");
            other.rollback();
        }

        assertThat(order.get(10, TimeUnit.SECONDS)).isInstanceOf(Order.class);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
    }

    @Test
    void 같은_구매자가_동시에_주문하면_같은_결제_대기_주문_하나를_받는다() throws InterruptedException {
        final Member buyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();
        // 두 요청이 모두 기존 주문이 없다고 본 뒤 매물 잠금에서 겹치게 한다.
        StatementGate.beforeListingLock = new CountDownLatch(2);

        final CountDownLatch ready = new CountDownLatch(2);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);
        final List<Object> results = new CopyOnWriteArrayList<>();

        final ExecutorService executor = Executors.newFixedThreadPool(2);
        for (int attempt = 0; attempt < 2; attempt++) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    results.add(orderService.pending(new OrderCreateRequest(LISTING_ID), buyer));
                } catch (final Exception e) {
                    results.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        final boolean finished = done.await(10, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(finished).isTrue();
        assertThat(results).hasSize(2).allSatisfy(result -> assertThat(result).isInstanceOf(Order.class));
        assertThat(results.stream().map(result -> ((Order) result).getId()).distinct()).hasSize(1);

        final Integer orderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE listing_id = ?", Integer.class, LISTING_ID);
        assertThat(orderCount).isEqualTo(1);
    }

    @Test
    void 판매자_탈퇴와_그_매물_주문이_동시에_오면_한쪽만_성공한다() throws InterruptedException {
        final Member buyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();

        final CountDownLatch ready = new CountDownLatch(2);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);
        final List<Object> results = new CopyOnWriteArrayList<>();
        final List<Runnable> tasks = List.of(
                () -> results.add(orderService.pending(new OrderCreateRequest(LISTING_ID), buyer)),
                () -> {
                    memberWithdrawalService.withdraw(SELLER_ID);
                    results.add("withdrawn");
                }
        );

        final ExecutorService executor = Executors.newFixedThreadPool(2);
        for (final Runnable task : tasks) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    task.run();
                } catch (final Exception e) {
                    results.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        final boolean finished = done.await(10, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(finished).isTrue();
        assertThat(results).hasSize(2);
        assertThat(results.stream().filter(Exception.class::isInstance)).hasSize(1);

        final Integer orderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE listing_id = ?", Integer.class, LISTING_ID);
        final boolean withdrawn = memberRepository.findById(SELLER_ID).orElseThrow().isWithdrawn();
        if (withdrawn) {
            assertThat(orderCount).isZero();
            assertThat(errorCodeOf(results)).isEqualTo(ErrorCode.LISTING_NOT_FOUND);
        } else {
            assertThat(orderCount).isEqualTo(1);
            assertThat(errorCodeOf(results)).isEqualTo(ErrorCode.MEMBER_HAS_ACTIVE_TRADE);
        }
    }

    @Test
    void 구매자_탈퇴와_그_구매자의_주문이_동시에_오면_한쪽만_성공한다() throws InterruptedException {
        final Member buyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();

        final List<Object> results = runTogether(
                () -> orderService.pending(new OrderCreateRequest(LISTING_ID), buyer),
                () -> {
                    memberWithdrawalService.withdraw(FIRST_BUYER_ID);
                    return "withdrawn";
                }
        );

        assertThat(results.stream().filter(Exception.class::isInstance)).hasSize(1);
        final Integer orderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE buyer_id = ?", Integer.class, FIRST_BUYER_ID);
        final boolean withdrawn = memberRepository.findById(FIRST_BUYER_ID).orElseThrow().isWithdrawn();
        if (withdrawn) {
            assertThat(orderCount).isZero();
            assertThat(errorCodeOf(results)).isEqualTo(ErrorCode.INVALID_TOKEN);
        } else {
            assertThat(orderCount).isEqualTo(1);
            assertThat(errorCodeOf(results)).isEqualTo(ErrorCode.MEMBER_HAS_ACTIVE_TRADE);
        }
    }

    @Test
    void 탈퇴한_구매자는_주문할_수_없다() {
        final Member staleBuyer = memberRepository.findById(FIRST_BUYER_ID).orElseThrow();
        memberWithdrawalService.withdraw(FIRST_BUYER_ID);

        assertThatThrownBy(() -> orderService.pending(new OrderCreateRequest(LISTING_ID), staleBuyer))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();
    }

    private List<Object> runTogether(final Callable<Object> first, final Callable<Object> second)
            throws InterruptedException {
        return runTogether(List.of(first, second));
    }

    private List<Object> runTogether(final List<Callable<Object>> tasks) throws InterruptedException {
        final CountDownLatch ready = new CountDownLatch(tasks.size());
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(tasks.size());
        final List<Object> results = new CopyOnWriteArrayList<>();
        final ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        for (final Callable<Object> task : tasks) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    results.add(task.call());
                } catch (final Exception e) {
                    results.add(e);
                } finally {
                    done.countDown();
                }
            });
        }
        ready.await();
        start.countDown();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        executor.shutdownNow();
        assertThat(results).hasSize(tasks.size());
        return results;
    }

    private ErrorCode errorCodeOf(final List<Object> results) {
        return results.stream()
                .filter(BusinessException.class::isInstance)
                .map(result -> ((BusinessException) result).getErrorCode())
                .findFirst()
                .orElseThrow();
    }

    private void insertMember(final long memberId) {
        jdbcTemplate.update(
                """
                INSERT INTO members (id, login_id, password, role, phone_number, address, token)
                VALUES (?, ?, 'encoded-password', 'MEMBER', '010-0000-0000', '가상 주소', ?)
                """,
                memberId,
                "member" + memberId,
                "token-" + memberId
        );
    }

    private void insertListing(final long listingId, final long sellerId) {
        jdbcTemplate.update(
                """
                INSERT INTO listings (id, seller_id, title, description, price, delivery_fee, category,
                                      condition_grade, width_cm, depth_cm, height_cm, sale_status,
                                      has_purchase_request, created_at, updated_at, deleted_at)
                VALUES (?, ?, '테스트 책상', '테스트 설명', 150000, 10000, 'DESK',
                        'A', 60, 60, 70, 'AVAILABLE', false, NOW(6), NOW(6), NULL)
                """,
                listingId,
                sellerId
        );
    }

    public static class StatementGate implements StatementInspector {
        static volatile CountDownLatch beforeListingLock;
        static volatile CountDownLatch beforeOrderInsert;
        static final AtomicInteger orderInserts = new AtomicInteger();

        @Override
        public String inspect(final String sql) {
            if (sql.contains("from listings") && sql.contains("for update")) {
                meet(beforeListingLock);
            } else if (sql.startsWith("insert into orders")) {
                orderInserts.incrementAndGet();
                meet(beforeOrderInsert);
            }
            return sql;
        }

        private static void meet(final CountDownLatch gate) {
            if (gate == null) {
                return;
            }
            gate.countDown();
            try {
                if (!gate.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("다른 요청이 같은 지점에 오지 않았습니다");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
