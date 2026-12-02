package com.bloxbean.cardano.yaci.store.common.aot;

import com.bloxbean.cardano.yaci.store.common.config.JsonColumnCloner;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/**
 * Keeps {@link JsonColumnCloner} in effect in native images.
 * <p>
 * hypersistence-utils reads {@code hypersistence-utils.properties} from the classpath and creates the configured
 * {@code hypersistence.utils.json.serializer} by name. Without the resource and the class in the image it silently
 * falls back to its own cloner, which only copies {@code Serializable} values, and the first save of a
 * non-Serializable JSON attribute (the epoch's {@code ProtocolParams}, at the first block) fails with "The JPA
 * specification requires that the entity attributes are Serializable" - sync stops at block 1.
 */
public class JsonColumnClonerRuntimeHints implements RuntimeHintsRegistrar {

    static final String CONFIGURATION = "hypersistence-utils.properties";

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.resources().registerPattern(CONFIGURATION);
        hints.reflection().registerType(JsonColumnCloner.class, MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                MemberCategory.INVOKE_PUBLIC_METHODS);
    }
}
