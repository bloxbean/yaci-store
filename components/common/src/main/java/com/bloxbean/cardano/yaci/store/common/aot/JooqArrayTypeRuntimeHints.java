package com.bloxbean.cardano.yaci.store.common.aot;

import org.jooq.DataType;
import org.jooq.impl.SQLDataType;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Registers the array classes of jOOQ's built-in data types for native images.
 * <p>
 * jOOQ 3.20+ eagerly creates an array data type for every built-in data type while {@link SQLDataType} initialises,
 * and looks the array class up with {@link Class#arrayType()}. In a GraalVM native image that returns {@code null}
 * for an array class the image does not contain (e.g. {@code org.jooq.types.UShort[]}), jOOQ then puts that
 * {@code null} into a {@code ConcurrentHashMap}, and {@code SQLDataType} - and with it {@code DefaultDSLContext}
 * - fails to initialise: no jOOQ {@code DSLContext} can be created, so the application does not start.
 * <p>
 * The element types are read from {@link SQLDataType}'s constants at build time (this registrar runs during Spring
 * AOT processing, on the JVM), so a jOOQ upgrade that adds a data type is covered without a change here.
 */
public class JooqArrayTypeRuntimeHints implements RuntimeHintsRegistrar {

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        for (Class<?> elementType : builtInElementTypes()) {
            hints.reflection().registerType(elementType.arrayType());
        }
    }

    /**
     * The Java types of {@link SQLDataType}'s public data type constants, except array types themselves (jOOQ does
     * not create arrays of arrays eagerly).
     */
    static Set<Class<?>> builtInElementTypes() {
        Set<Class<?>> types = new LinkedHashSet<>();
        for (Field field : SQLDataType.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && DataType.class.isAssignableFrom(field.getType())) {
                try {
                    Class<?> type = ((DataType<?>) field.get(null)).getType();
                    if (!type.isArray()) {
                        types.add(type);
                    }
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("Cannot read SQLDataType." + field.getName(), e);
                }
            }
        }
        return types;
    }
}
