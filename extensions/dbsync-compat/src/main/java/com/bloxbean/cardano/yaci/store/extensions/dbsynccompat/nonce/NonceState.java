package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

/**
 * The epoch nonce of {@code epoch} and the rolling state the next epoch's nonce is derived from, as one
 * {@code epoch_nonce} row stores it. A null array is the neutral nonce.
 *
 * @param epoch     epoch the nonce belongs to
 * @param nonce     the epoch nonce (db-sync's {@code epoch_param.nonce})
 * @param evolving  evolving nonce after the last block before {@code epoch}
 * @param candidate candidate nonce after the last block before {@code epoch}
 * @param lab       nonce of the previous block hash of the last block before {@code epoch}: the "last applied block"
 *                  nonce the next epoch's nonce is combined with
 */
public record NonceState(int epoch, byte[] nonce, byte[] evolving, byte[] candidate, byte[] lab) {
}
