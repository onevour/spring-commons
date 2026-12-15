package com.onevour.core.registry.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * pindah database terakhir tenant
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryMove {

    public static final String MOVING = "MOVING";

    public static final String DONE = "DONE";

    public static final String FAILED = "FAILED";

    /** MOVING / DONE / FAILED */
    private String status;

    private String error;

    /** database tujuan */
    private RegistryDatabase target;
}
