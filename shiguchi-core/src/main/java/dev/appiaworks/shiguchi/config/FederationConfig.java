package dev.appiaworks.shiguchi.config;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Apollo Federation support on the GraphQL surface, which makes the gateway a subgraph a router
 * can compose with others rather than a standalone endpoint.
 */
@Data
@NoArgsConstructor
public class FederationConfig {
    /**
     * Enable Apollo Federation v1/v2 subgraph protocol:
     *  - Emits @key directives on types with batch_key fields
     *  - Exposes _service { sdl } query for router schema fetching
     *  - Exposes _entities(representations) query for cross-service entity resolution
     */
    private boolean enabled = false;

    /**
     * Most representations one {@code _entities} call may carry; a larger call is rejected with a
     * GraphQL error and loads nothing. Each representation can cost a backend call, and the query
     * cost budget counts {@code _entities} as a single field, so the cap bounds the fan-out. 0 or
     * negative disables the cap.
     */
    private int maxRepresentations = 100;
}
