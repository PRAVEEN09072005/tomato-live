package com.tomatolive.rider;

import java.util.List;

/** Response envelope for {@code GET /api/riders/{id}/offers}. */
public record OffersResponse(List<OfferSummary> offers) {
}
