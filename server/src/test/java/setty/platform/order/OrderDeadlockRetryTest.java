package setty.platform.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import setty.platform.listing.storage.ListingImageStorage;
import setty.platform.member.domain.Member;
import setty.platform.member.repository.MemberRepository;
import setty.platform.order.controller.dto.OrderCreateRequest;
import setty.platform.order.repository.OrderRepository;
import setty.platform.order.service.OrderService;
import setty.support.MySqlIntegrationTestSupport;

@SpringBootTest
class OrderDeadlockRetryTest extends MySqlIntegrationTestSupport {

    private static final int DEADLOCK = 1213;
    private static final int LOCK_WAIT_TIMEOUT = 1205;

    @Autowired
    private OrderService orderService;

    @Autowired
    private MemberRepository memberRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private OrderRepository orderRepository;

    @MockitoBean
    private ListingImageStorage listingImageStorage;

    @BeforeEach
    void setUp() {
        cleanUp();
        for (final long memberId : new long[]{101L, 202L}) {
            jdbcTemplate.update(
                    """
                    INSERT INTO members (id, login_id, password, role, phone_number, address, token)
                    VALUES (?, ?, 'encoded-password', 'MEMBER', '010-0000-0000', '가상 주소', ?)
                    """,
                    memberId, "member" + memberId, "token-" + memberId);
        }
        jdbcTemplate.update(
                """
                INSERT INTO listings (id, seller_id, title, description, price, delivery_fee, category,
                                      condition_grade, width_cm, depth_cm, height_cm, sale_status,
                                      has_purchase_request, created_at, updated_at, deleted_at)
                VALUES (11, 101, '테스트 책상', '테스트 설명', 150000, 10000, 'DESK',
                        'A', 60, 60, 70, 'AVAILABLE', false, NOW(6), NOW(6), NULL)
                """);
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM EVENT_PUBLICATION");
        jdbcTemplate.update("DELETE FROM orders");
        jdbcTemplate.update("DELETE FROM listings");
        jdbcTemplate.update("DELETE FROM members");
    }

    @Test
    void 교착이_계속되면_세_번_더_시도한_뒤_주문과_매물_선점을_남기지_않고_실패한다() {
        assertOrderFailsAfter(DEADLOCK, 4);
    }

    @Test
    void 교착이_아닌_잠금_오류는_다시_시도하지_않는다() {
        assertOrderFailsAfter(LOCK_WAIT_TIMEOUT, 1);
    }

    private void assertOrderFailsAfter(final int errorCode, final int attempts) {
        final Member buyer = memberRepository.findById(202L).orElseThrow();
        final CannotAcquireLockException failure =
                new CannotAcquireLockException("잠금 실패", new SQLException("잠금 실패", "40001", errorCode));
        doThrow(failure).when(orderRepository).saveAndFlush(any());

        assertThatThrownBy(() -> orderService.pending(new OrderCreateRequest(11L), buyer)).isSameAs(failure);

        verify(orderRepository, times(attempts)).saveAndFlush(any());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT has_purchase_request FROM listings WHERE id = 11", Boolean.class)).isFalse();
    }
}
