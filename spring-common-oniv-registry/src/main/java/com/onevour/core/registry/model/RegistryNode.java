package com.onevour.core.registry.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * server database (node) milik satu aplikasi di registry
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryNode {

    public static final String POSTGRESQL = "postgresql";

    public static final String MARIADB = "mariadb";

    private String nodeKey;

    /** postgresql / mariadb */
    private String engine;

    private String host;

    private int port;

    /** SHARED / DEDICATED / ISOLATED */
    private String tier;

    private boolean active;
}
