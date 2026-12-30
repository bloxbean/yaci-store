package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The watch list in normal form: addresses trimmed (otherwise as given), policy ids lowercase hex, blank entries
 * dropped, each list sorted and without duplicates. Two configurations that differ only in order, case of a policy id, blank entries or duplicates are the
 * same list and have the same {@link #fingerprint()}.
 *
 * @param addresses watched addresses
 * @param policies  watched policy ids, 56 lowercase hex characters each
 */
public record WatchList(List<String> addresses, List<String> policies) {

    private static final Pattern POLICY_ID = Pattern.compile("^[0-9a-f]{56}$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Sorts each list and removes duplicates; the entries themselves are kept as given. */
    public WatchList {
        addresses = List.copyOf(new TreeSet<>(addresses));
        policies = List.copyOf(new TreeSet<>(policies));
    }

    /**
     * Builds the normal form of the configured watch list: addresses trimmed, policy ids trimmed and lowercased, blank
     * entries dropped.
     *
     * @param properties supplies the configured addresses and policy ids
     * @return the watch list
     * @throws IllegalArgumentException if a configured policy id is not 56 hex characters
     */
    public static WatchList of(DbSyncCompatProperties properties) {
        List<String> addresses = properties.getWatchAddresses().stream().map(String::trim).filter(a -> !a.isEmpty()).toList();
        List<String> policies = properties.getWatchPolicies().stream().map(String::trim).filter(p -> !p.isEmpty())
                .map(WatchList::policyId).toList();
        return new WatchList(addresses, policies);
    }

    /** Reads what {@link #toJson()} wrote. */
    static WatchList fromJson(String json) {
        try {
            return MAPPER.readValue(json, WatchList.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("store_state.data.watchList is not a watch list: " + json, e);
        }
    }

    /** {@code {"addresses":[...],"policies":[...]}}, in normal form. */
    String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SHA-256 (hex) of {@link #toJson()}. */
    String fingerprint() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(toJson().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The identifiers of this list that {@code other} does not have. */
    WatchList minus(WatchList other) {
        return new WatchList(without(addresses, other.addresses), without(policies, other.policies));
    }

    @JsonIgnore
    boolean isEmpty() {
        return addresses.isEmpty() && policies.isEmpty();
    }

    String[] addressArray() {
        return addresses.toArray(String[]::new);
    }

    String[] policyArray() {
        return policies.toArray(String[]::new);
    }

    private static List<String> without(List<String> from, Collection<String> remove) {
        List<String> left = new ArrayList<>(from);
        left.removeAll(remove);
        return left;
    }

    private static String policyId(String configured) {
        String p = configured.trim().toLowerCase(Locale.ROOT);
        if (!POLICY_ID.matcher(p).matches()) {
            throw new IllegalArgumentException("store.dbsync-compat.watch-policies: '" + configured
                    + "' is not a 56 hex character policy id");
        }
        return p;
    }
}
