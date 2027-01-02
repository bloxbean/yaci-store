package com.bloxbean.cardano.yaci.store.script.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Objects;

@Data
@Builder(toBuilder = true)
@AllArgsConstructor
@NoArgsConstructor
public class Datum {
    private String hash;
    private String datum;
    private String createdAtTx;
    private Long slot;
    //Position of the transaction in its block. Only used to order datums of one batch; not stored.
    private Integer txIndex;

    public Datum(String hash, String datum, String createdAtTx, Long slot) {
        this(hash, datum, createdAtTx, slot, null);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Datum datum = (Datum) o;
        return Objects.equals(hash, datum.hash);
    }

    @Override
    public int hashCode() {
        return Objects.hash(hash);
    }
}
