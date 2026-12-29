package com.bloxbean.cardano.yaci.store.governance.storage.impl.repository;

import com.bloxbean.cardano.yaci.store.governance.storage.impl.model.DRepEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface DRepRepository extends JpaRepository<DRepEntity, String> {
    @Query("SELECT d FROM DRepEntity d WHERE d.drepId =:dRepId AND d.epoch <= :epoch ORDER BY d.slot DESC, d.ledgerTxIndex DESC, d.certIndex DESC limit 1")
    Optional<DRepEntity> findRecentByDRepIdAndEpoch(String dRepId, Integer epoch);

    @Query("SELECT d FROM DRepEntity d WHERE d.drepId =:dRepId AND d.epoch <= :epoch " +
            "AND d.status = com.bloxbean.cardano.yaci.store.governance.domain.DRepStatus.REGISTERED " +
            "AND (d.slot < :slot OR (d.slot = :slot AND (d.ledgerTxIndex < :ledgerTxIndex OR (d.ledgerTxIndex = :ledgerTxIndex AND d.certIndex < :certIndex)))) " +
            "ORDER BY d.slot DESC, d.ledgerTxIndex DESC, d.certIndex DESC limit 1")
    Optional<DRepEntity> findRecentRegistrationByDRepIdAndEpochBefore(String dRepId, Integer epoch, Long slot, Integer ledgerTxIndex, Integer certIndex);

    int deleteBySlotGreaterThan(long slot);
}
