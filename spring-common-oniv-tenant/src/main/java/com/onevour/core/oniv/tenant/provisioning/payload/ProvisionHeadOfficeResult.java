package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** jawaban POST /tenants/{id}/head-office */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionHeadOfficeResult {

    public static final String DONE = "DONE";
    public static final String ALREADY_DONE = "ALREADY_DONE";

    /** DONE: diubah sekarang; ALREADY_DONE: HO aplikasi sudah di site tujuan (panggilan ulang) */
    private String status;
}
