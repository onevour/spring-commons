package com.onevour.core.registry.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * satu halaman hasil registry
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryPage<T> {

    private List<T> values = new ArrayList<>();

    private long elementTotal;

    private int page;

    private int pageTotal;

    private boolean first;

    private boolean last;

    private boolean empty;
}
