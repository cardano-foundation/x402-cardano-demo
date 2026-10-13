package demo.facilitator;

/**
 * What GET /health publishes, so the resource server can size its facilitator timeout.
 *
 * @param network the one network served
 * @param confirmationTimeoutMs the bounded wait per settle call
 * @param acceptMempool whether confirmation level -1 is offered
 */
record FacilitatorSettings(String network, long confirmationTimeoutMs, boolean acceptMempool) {}
