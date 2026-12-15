package com.onevour.core.registry.model;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * daftar / ubah node (PUT .../nodes/{node_key})
 */
@Data
@NoArgsConstructor
public class RegistryNodeRequest {

    private String engine;

    private String host;

    private Integer port;

    private String tier;

    private Boolean active;
}
