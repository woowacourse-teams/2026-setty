package setty.delivery.application;

import setty.delivery.domain.DriverId;
import setty.delivery.domain.delivery.Delivery;

/**
 * 배송 요청 한 건이 목록에 새로 보이거나 빠졌음을 나타내는 배송 모듈 내부 이벤트다.
 * 수락이나 배차 취소라면 도착지가 달라진 배송원을 함께 담는다(그 밖에는 null).
 * 바뀐 내용은 담지 않으므로 수신자가 현재 상태를 읽는다. 칸 캐시는 바뀐 요청의 칸 쌍만 다시 읽는다.
 */
public record DeliveryRequestsChanged(long deliveryId, Integer pickupCell, Integer deliveryCell, Long driverId) {

    public static DeliveryRequestsChanged of(final Delivery delivery) {
        return of(delivery, null);
    }

    public static DeliveryRequestsChanged of(final Delivery delivery, final DriverId driverId) {
        return new DeliveryRequestsChanged(
                delivery.getId().value(), delivery.getRoute().pickupCell(), delivery.getRoute().deliveryCell(),
                driverId == null ? null : driverId.value());
    }
}
