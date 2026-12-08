package com.bloxbean.cardano.yaci.store.common.aot;

import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.util.ClassUtils;

/**
 * Lets jOOQ convert JSON values in native images.
 * <p>
 * jOOQ's JSON conversion ({@code org.jooq.impl.Convert._JSON}) finds Jackson by reflection when it is first used: it
 * creates an {@code ObjectMapper}, registers a {@code JavaTimeModule} through {@code registerModule}, and looks up
 * {@code readValue} and {@code writeValueAsString}. Without metadata the first lookup throws an {@code Error} that
 * escapes jOOQ's {@code catch (Exception)}, {@code Convert._JSON} fails to initialise, and every later JSON conversion
 * fails with "Could not initialize class org.jooq.impl.Convert$_JSON" - the AdaPot reward calculation job never
 * succeeds.
 */
public class JooqJsonRuntimeHints implements RuntimeHintsRegistrar {

    // Jackson 2, which jOOQ tries first, and Jackson 3, its fallback.
    static final String[] OBJECT_MAPPERS = {
            "com.fasterxml.jackson.databind.ObjectMapper",
            "tools.jackson.databind.ObjectMapper"
    };
    static final String JAVA_TIME_MODULE = "com.fasterxml.jackson.datatype.jsr310.JavaTimeModule";

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        if (!ClassUtils.isPresent("org.jooq.impl.DSL", classLoader)) {
            return;
        }
        for (String mapper : OBJECT_MAPPERS) {
            if (ClassUtils.isPresent(mapper, classLoader)) {
                // jOOQ's Reflect looks registerModule up among the public methods
                hints.reflection().registerType(TypeReference.of(mapper),
                        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.INVOKE_PUBLIC_METHODS);
            }
        }
        if (ClassUtils.isPresent(JAVA_TIME_MODULE, classLoader)) {
            hints.reflection().registerType(TypeReference.of(JAVA_TIME_MODULE),
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        }
    }
}
