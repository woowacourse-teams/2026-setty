package setty.delivery.api.dto;

import java.time.Instant;
import setty.delivery.application.readmodel.DeliveryRequest;
import setty.delivery.domain.delivery.DeliveryStatus;

public record DeliveryRequestSummaryResponse(
        long deliveryId,
        String itemName,
        String category,
        String thumbnailUrl,
        String pickupAddress,
        String deliveryAddress,
        long deliveryFee,
        Integer estimatedDistanceMeters,
        DeliveryStatus status,
        Instant requestedAt
) {

    public static DeliveryRequestSummaryResponse from(final DeliveryRequest.Summary summary, final String thumbnailUrl,
                                                      final Integer estimatedDistanceMeters) {
        return new DeliveryRequestSummaryResponse(
                summary.deliveryId(),
                summary.itemName(),
                summary.category(),
                thumbnailUrl,
                summary.pickupAddress(),
                summary.deliveryAddress(),
                summary.deliveryFee(),
                estimatedDistanceMeters,
                summary.status(),
                summary.requestedAt()
        );
    }

    public static DeliveryRequestSummaryResponse from(final DeliveryRequest.Detail detail, final String thumbnailUrl,
                                                      final Integer estimatedDistanceMeters) {
        return new DeliveryRequestSummaryResponse(
                detail.deliveryId(),
                detail.itemName(),
                detail.category(),
                thumbnailUrl,
                detail.pickupAddress(),
                detail.deliveryAddress(),
                detail.deliveryFee(),
                estimatedDistanceMeters,
                detail.status(),
                detail.requestedAt()
        );
    }
}
