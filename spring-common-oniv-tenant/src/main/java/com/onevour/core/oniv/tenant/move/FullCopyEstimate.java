package com.onevour.core.oniv.tenant.move;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Perkiraan salin utuh saat cutover (tenant maintenance): tabel yang tidak bisa disalin bertahap beserta jumlah baris
 * tenant, total, dan lama perkiraan. Tidak cocok = ada tabel di atas {@link MoveLimits#getFullCopyMaxRows()} atau
 * perkiraan di atas {@link MoveLimits#getCutoverTarget()}.
 */
public final class FullCopyEstimate {

    private final List<TenantRows.FullCopy> tables;
    private final List<TenantRows.FullCopy> tooBig = new ArrayList<>();
    private final long rows;
    private final long seconds;
    private final long maxRows;
    private final long targetSeconds;

    private FullCopyEstimate(List<TenantRows.FullCopy> tables, MoveLimits limits) {
        this.tables = Collections.unmodifiableList(new ArrayList<>(tables));
        long total = 0;
        for (TenantRows.FullCopy each : tables) {
            total += each.getRows();
            if (each.getRows() > limits.getFullCopyMaxRows()) tooBig.add(each);
        }
        long rate = Math.max(1, limits.getFullCopyRowsPerSecond());
        this.rows = total;
        this.seconds = (total + rate - 1) / rate;
        this.maxRows = limits.getFullCopyMaxRows();
        this.targetSeconds = limits.getCutoverTarget().getSeconds();
    }

    public static FullCopyEstimate of(List<TenantRows.FullCopy> tables, MoveLimits limits) {
        return new FullCopyEstimate(tables, limits);
    }

    public boolean isSuitable() {
        return tooBig.isEmpty() && seconds <= targetSeconds;
    }

    /** tabel salin utuh di atas batas baris, atau semua tabel salin utuh bila hanya perkiraannya yang terlalu lama */
    public List<TenantRows.FullCopy> getOffending() {
        return tooBig.isEmpty() && !isSuitable() ? tables : Collections.unmodifiableList(tooBig);
    }

    public List<TenantRows.FullCopy> getTables() {
        return tables;
    }

    public long getRows() {
        return rows;
    }

    public long getSeconds() {
        return seconds;
    }

    public long getMaxRows() {
        return maxRows;
    }

    public long getTargetSeconds() {
        return targetSeconds;
    }

    /** pesan error (dicatat di FAILED dan body 409) */
    public String message() {
        StringBuilder text = new StringBuilder(OnlineMoveNotSuitableException.ERROR + ": salin utuh saat cutover terlalu besar");
        for (TenantRows.FullCopy each : tooBig) {
            text.append("; tabel ").append(each.getTable()).append(' ').append(each.getRows()).append(" baris > ").append(maxRows);
        }
        if (seconds > targetSeconds) {
            text.append("; perkiraan cutover ").append(seconds).append(" detik (").append(rows).append(" baris) > target ")
                    .append(targetSeconds).append(" detik");
        }
        return text.toString();
    }
}
