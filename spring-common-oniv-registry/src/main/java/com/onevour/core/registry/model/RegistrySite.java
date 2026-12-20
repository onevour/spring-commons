package com.onevour.core.registry.model;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * site tambahan tenant (HR); database site = database tenant
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistrySite {

    private String onivTenantId;

    private String siteId;

    private String siteCode;

    private boolean main;

    private String status;

    private String suspendReason;

    /** modul / limit / zona waktu site sendiri (langganan per site); kosong = ikut atribut tenant */
    private Map<String, Object> attributes;
}
