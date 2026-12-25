package com.tomato.live.tracking;

import com.tomato.live.location.LocationDtos.RiderCoordinates;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.tracking.TrackingDtos.EtaEstimate;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class EtaCalculator {

    private static final double EARTH_RADIUS_METERS = 6_371_000.0;
    private static final double ROAD_TORTUOSITY_FACTOR = 1.30;
    private static final double AVG_RIDER_SPEED_MPS = 24_000.0 / 3600.0; // 24 km/h

    private static final int PLACED_PREP_BUFFER_SECONDS = 600;   // 10 min
    private static final int ACCEPTED_PREP_BUFFER_SECONDS = 420; // 7 min
    private static final int READY_UNASSIGNED_BUFFER_SECONDS = 240;
    private static final int READY_PICKUP_BUFFER_SECONDS = 120;  // 2 min handoff

    public EtaEstimate estimate(
            OrderStatus status,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng,
            RiderCoordinates riderCoords,
            Instant now
    ) {
        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return new EtaEstimate(0, 0, 0, null);
        }

        double restaurantToCustomer = haversineMeters(restaurantLat, restaurantLng, deliveryLat, deliveryLng);
        double distanceMeters;
        int bufferSeconds;

        switch (status) {
            case PLACED -> {
                distanceMeters = restaurantToCustomer;
                bufferSeconds = PLACED_PREP_BUFFER_SECONDS;
            }
            case ACCEPTED -> {
                distanceMeters = restaurantToCustomer;
                bufferSeconds = ACCEPTED_PREP_BUFFER_SECONDS;
            }
            case READY -> {
                if (riderCoords != null) {
                    double riderToRestaurant = haversineMeters(
                            riderCoords.lat(), riderCoords.lng(), restaurantLat, restaurantLng);
                    distanceMeters = riderToRestaurant + restaurantToCustomer;
                    bufferSeconds = READY_PICKUP_BUFFER_SECONDS;
                } else {
                    distanceMeters = restaurantToCustomer;
                    bufferSeconds = READY_UNASSIGNED_BUFFER_SECONDS;
                }
            }
            case PICKED_UP -> {
                distanceMeters = riderCoords != null
                        ? haversineMeters(riderCoords.lat(), riderCoords.lng(), deliveryLat, deliveryLng)
                        : restaurantToCustomer;
                bufferSeconds = 0;
            }
            default -> {
                return new EtaEstimate(0, 0, 0, null);
            }
        }

        int travelSeconds = (int) Math.round((distanceMeters * ROAD_TORTUOSITY_FACTOR) / AVG_RIDER_SPEED_MPS);
        int totalSeconds = Math.max(distanceMeters < 25.0 ? 15 : 30, travelSeconds + bufferSeconds);
        int roundedDistance = (int) Math.round(distanceMeters);
        int etaMinutes = Math.max(1, (int) Math.ceil(totalSeconds / 60.0));

        return new EtaEstimate(
                roundedDistance,
                totalSeconds,
                etaMinutes,
                now.plusSeconds(totalSeconds)
        );
    }

    public double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double radLat1 = Math.toRadians(lat1);
        double radLat2 = Math.toRadians(lat2);

        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(radLat1) * Math.cos(radLat2)
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_METERS * c;
    }
}
