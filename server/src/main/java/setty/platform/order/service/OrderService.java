package setty.platform.order.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import setty.common.OrderCancellationRequested;
import setty.common.OrderCancellationDeclined;
import setty.common.CancellationRejectionReasons;
import setty.common.OrderCancelled;
import setty.common.OrderConfirmed;
import setty.common.OrderStatusNotified;
import setty.global.exception.BusinessException;
import setty.global.exception.ErrorCode;
import setty.platform.listing.application.ListingService;
import setty.platform.listing.application.ListingView;
import setty.platform.listing.domain.Listing;
import setty.platform.listing.repository.ListingRepository;
import setty.platform.member.domain.Member;
import setty.platform.member.repository.MemberRepository;
import setty.platform.order.config.PendingOrderExpirationProperties;
import setty.platform.order.controller.dto.MyOrderResponse;
import setty.platform.order.controller.dto.OrderCancellationResponse;
import setty.platform.order.controller.dto.OrderCreateRequest;
import setty.platform.order.domain.Order;
import setty.platform.order.domain.OrderPlace;
import setty.platform.order.domain.OrderStatus;
import setty.platform.order.repository.OrderRepository;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final ListingService listingService;
    private final ListingRepository listingRepository;
    private final MemberRepository memberRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;
    private final PendingOrderExpirationProperties pendingOrderExpirationProperties;
    private final OrderStatusNotifier orderStatusNotifier;

    public OrderService(
            final OrderRepository orderRepository,
            final ListingService listingService,
            final ListingRepository listingRepository,
            final MemberRepository memberRepository,
            final ApplicationEventPublisher eventPublisher,
            final Clock clock,
            final PendingOrderExpirationProperties pendingOrderExpirationProperties,
            final OrderStatusNotifier orderStatusNotifier
    ) {
        this.orderRepository = orderRepository;
        this.listingService = listingService;
        this.listingRepository = listingRepository;
        this.memberRepository = memberRepository;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.pendingOrderExpirationProperties = pendingOrderExpirationProperties;
        this.orderStatusNotifier = orderStatusNotifier;
    }

    // 결제 대기 주문 생성 — 결제 전이므로 OrderConfirmed(배차 요청)를 발행하지 않는다.
    // 같은 구매자가 결제창을 닫고 다시 결제하면 새 주문 대신 만료 전 결제 대기 주문을 같은 만료 시각으로 돌려준다.
    // 만료된 주문이 있던 매물들에 주문이 몰리면 유니크 인덱스의 중복 검사가 같은 구간을 잠가 INSERT끼리 교착할 수 있다.
    // 교착이면 MySQL이 트랜잭션을 모두 되돌리므로 새 트랜잭션에서 처음부터 다시 시도한다.
    @Retryable(predicate = DeadlockRetryPredicate.class, maxRetries = 3, delay = 50, jitter = 30)
    @Transactional
    public Order pending(final OrderCreateRequest request, final Member buyer) {
        final Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        final Optional<Order> payable =
                orderRepository.findPayableByListingIdAndBuyerId(request.listingId(), buyer.getId(), now);
        if (payable.isPresent()) {
            return payable.get();
        }
        // 잠금 없이 먼저 거절해, 만료 배치가 매물을 잠그고 있는 동안 같은 매물의 주문이 잠금을 기다리지 않게 한다.
        if (orderRepository.existsByListingIdAndOrderStatusNotIn(
                request.listingId(), List.of(OrderStatus.EXPIRED, OrderStatus.CANCELLED))) {
            throw new BusinessException(ErrorCode.ALREADY_ORDERED);
        }
        // 구매자 행을 먼저 잠가 같은 구매자의 탈퇴와 순서를 정한다. 탈퇴가 먼저 끝났으면 주문을 받지 않는다.
        // 탈퇴도 회원 행 다음에 매물 행을 잠그므로 잠그는 순서가 같아 서로 기다리다 멈추지 않는다.
        if (memberRepository.lockActiveIdForShare(buyer.getId()).isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
        // 매물 행을 잠가 같은 매물의 주문 시도를 직렬화하고, 잠금을 기다리는 사이 같은 구매자가 만든 주문이 있으면 그것을 돌려준다.
        // 주문이 없을 때 주문을 잠금 조회하면 MySQL이 빈 구간을 잠가 다른 매물의 주문 INSERT와 교착될 수 있으므로, 구매 신청이 있는 매물만 조회한다.
        final boolean hasPurchaseRequest = listingRepository.findActiveByIdForUpdate(request.listingId())
                .filter(Listing::hasPurchaseRequest)
                .isPresent();
        if (hasPurchaseRequest) {
            final Optional<Order> createdWhileWaiting =
                    orderRepository.findPayableByListingIdAndBuyerIdForUpdate(request.listingId(), buyer.getId(), now);
            if (createdWhileWaiting.isPresent()) {
                return createdWhileWaiting.get();
            }
        }

        final ListingView.PurchaseInfo purchase =
                listingService.registerPurchaseRequest(
                        request.listingId(), buyer.getId(), buyer.getDongCode(), buyer.getZipCode());
        final Member seller = memberRepository.findById(purchase.sellerId())
                .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR));

        try {
            return orderRepository.saveAndFlush(Order.pending(
                    request.listingId(),
                    buyer.getId(),
                    now.plus(pendingOrderExpirationProperties.timeout()),
                    purchase.deliveryFee(),
                    new OrderPlace(seller.getAddress(), seller.getPhoneNumber(), purchase.dongCode(),
                            purchase.zipCode(), managementNumberOf(seller)),
                    new OrderPlace(buyer.getAddress(), buyer.getPhoneNumber(), buyer.getDongCode(),
                            buyer.getZipCode(), managementNumberOf(buyer)),
                    now
            ));
        } catch (final DataIntegrityViolationException e) {
            throw new BusinessException(ErrorCode.ALREADY_ORDERED);
        }
    }

    // 표준 주소는 해석에 성공한 회원만 값이 있다. 출발지 우편번호는 회원이 아니라 매물 구역(PurchaseInfo)에서 온다.
    private static String managementNumberOf(final Member member) {
        return member.getResolvedAddress() == null ? null : member.getResolvedAddress().getManagementNumber();
    }

    // 승인을 받아들인(PAID) 주문을 확정하고 배송 요청 이벤트를 발행한다. 이미 확정 이후면 아무것도 하지 않는다(멱등).
    @Transactional
    public void confirmPaid(final Long orderId) {
        if (orderId == null || orderId <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }

        final Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (!order.requestDelivery()) {
            return;
        }

        final Listing listing = listingRepository.findById(order.getListingId())
                .orElseThrow(() -> new BusinessException(ErrorCode.LISTING_NOT_FOUND));
        // 출발지·배송지는 주문 시점 값을 쓴다(docs/policy/delivery.md). 도입 전 주문만 지금 회원 정보로 대신한다.
        final OrderPlace pickup = order.getPickup() != null ? order.getPickup() : currentPickup(listing);
        final OrderPlace destination = order.getDestination() != null
                ? order.getDestination() : currentDestination(order.getBuyerId());
        eventPublisher.publishEvent(new OrderConfirmed(
                order.getId(),
                listing.getTitle(),
                listing.getCategory().name(),
                pickup.address(),
                destination.address(),
                order.getDeliveryFee() == null ? listing.getDeliveryFee() : order.getDeliveryFee(),
                pickup.phoneNumber(),
                destination.phoneNumber(),
                listing.getId(),
                listing.getSellerId(),
                listing.getPrice(),
                destination.dongCode(),
                pickup.dongCode(),
                pickup.zipCode(),
                destination.zipCode(),
                pickup.managementNumber(),
                destination.managementNumber()
        ));
        orderStatusNotifier.notify(order, OrderStatusNotified.Change.CONFIRMED, clock.instant());
    }

    private OrderPlace currentPickup(final Listing listing) {
        final Member seller = memberRepository.findById(listing.getSellerId())
                .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR));
        return new OrderPlace(seller.getAddress(), seller.getPhoneNumber(), listing.getDongCode(), null, null);
    }

    // 배송지 저장 전 주문은 행정동도 저장하지 않았으므로 지금 회원 동을 쓰지 않는다(배송비 계산에 쓴 동이 아니다).
    private OrderPlace currentDestination(final Long buyerId) {
        final Member buyer = memberRepository.findById(buyerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR));
        return new OrderPlace(buyer.getAddress(), buyer.getPhoneNumber(), null, null, null);
    }

    @Transactional
    public OrderCancellationResponse requestCancellation(final Long orderId, final Long buyerId) {
        if (orderId == null || orderId <= 0 || buyerId == null || buyerId <= 0) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }

        final Order order = orderRepository.findByIdAndBuyerIdForUpdate(orderId, buyerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        final String cancellationRequestId = UUID.randomUUID().toString();
        final boolean cancelStarted = order.requestCancellation(cancellationRequestId);
        final OrderCancellationResponse response = OrderCancellationResponse.from(order);
        if (cancelStarted) {
            eventPublisher.publishEvent(new OrderCancellationRequested(
                    order.getId(),
                    order.getCancellationRequestId()
            ));
        }
        return response;
    }

    @Transactional
    public void confirmCancellation(
            final Long orderId,
            final String cancellationRequestId,
            final Instant decidedAt
    ) {
        validateCancellationResult(orderId, cancellationRequestId, decidedAt);

        final Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (!order.confirmCancellation(cancellationRequestId)) {
            return;
        }

        eventPublisher.publishEvent(new OrderCancelled(
                order.getId(),
                order.getListingId(),
                cancellationRequestId,
                clock.instant()
        ));
        orderStatusNotifier.notify(order, OrderStatusNotified.Change.CANCELLED_BY_BUYER, decidedAt);
    }

    @Transactional
    public void rejectCancellation(
            final Long orderId,
            final String cancellationRequestId,
            final Instant decidedAt
    ) {
        rejectCancellation(orderId, cancellationRequestId, decidedAt,
                CancellationRejectionReasons.DRIVER_ACCEPTED_OR_LATER);
    }

    @Transactional
    public void rejectCancellation(
            final Long orderId,
            final String cancellationRequestId,
            final Instant decidedAt,
            final String reasonCode
    ) {
        validateCancellationResult(orderId, cancellationRequestId, decidedAt);

        final Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        if (order.rejectCancellation(cancellationRequestId)) {
            final String reason = reasonCode == null
                    ? CancellationRejectionReasons.DRIVER_ACCEPTED_OR_LATER : reasonCode;
            eventPublisher.publishEvent(new OrderCancellationDeclined(
                    orderId, cancellationRequestId, decidedAt, reason));
            orderStatusNotifier.notify(order, OrderStatusNotified.Change.CANCELLATION_REJECTED, decidedAt);
        }
    }

    private void validateCancellationResult(
            final Long orderId,
            final String cancellationRequestId,
            final Instant decidedAt
    ) {
        if (orderId == null || orderId <= 0
                || cancellationRequestId == null || cancellationRequestId.isBlank()
                || decidedAt == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
    }

    @Transactional(readOnly = true)
    public List<MyOrderResponse> findMyOrders(final Long buyerId) {
        final List<Order> orders = orderRepository.findAllByBuyerIdOrderByIdDesc(buyerId);
        final List<Long> listingIds = orders.stream().map(Order::getListingId).distinct().toList();
        final Map<Long, ListingView.Summary> listings = listingService.findSummaries(listingIds, null, null).stream()
                .collect(Collectors.toMap(ListingView.Summary::id, Function.identity()));

        return orders.stream()
                .map(order -> MyOrderResponse.of(order, listings.get(order.getListingId())))
                .toList();
    }

    @Transactional(readOnly = true)
    public MyOrderResponse findMyOrder(final Long orderId, final Long buyerId) {
        final Order order = orderRepository.findByIdAndBuyerId(orderId, buyerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
        final ListingView.Summary listing = listingService.findSummaries(List.of(order.getListingId()), null, null).stream()
                .findFirst()
                .orElse(null);
        return MyOrderResponse.of(order, listing);
    }
}
