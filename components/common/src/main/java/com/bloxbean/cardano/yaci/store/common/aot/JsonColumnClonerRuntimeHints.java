package com.bloxbean.cardano.yaci.store.common.aot;

import jakarta.persistence.Entity;
import org.hibernate.annotations.Type;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Keeps {@code JsonColumnCloner} in effect, and able to copy, in native images.
 * <p>
 * hypersistence-utils reads {@code hypersistence-utils.properties} from the classpath and creates the configured
 * {@code hypersistence.utils.json.serializer} by name. Without the resource and the class in the image it silently
 * falls back to its own cloner, which only copies {@code Serializable} values, and the first save of a
 * non-Serializable JSON attribute (the epoch's {@code ProtocolParams}, at the first block) fails with "The JPA
 * specification requires that the entity attributes are Serializable" - sync stops at block 1.
 * <p>
 * The cloner copies a {@code Serializable} value with Java serialization, which in a native image needs serialization
 * metadata for every class in the value (a pool's {@code Set<String>} of owners is a {@code HashSet}). The value types
 * of the {@code @Type(JsonType.class)} attributes of the entities under {@value #BASE_PACKAGE} are found during Spring
 * AOT processing, with the JDK collections that hold them, so a new JSON column needs no change here.
 */
public class JsonColumnClonerRuntimeHints implements RuntimeHintsRegistrar {

    static final String CONFIGURATION = "hypersistence-utils.properties";
    // By name: hypersistence-utils is optional (compileOnly here), and the cloner implements one of its interfaces.
    static final String JSON_TYPE = "io.hypersistence.utils.hibernate.type.json.JsonType";
    static final String CLONER = "com.bloxbean.cardano.yaci.store.common.config.JsonColumnCloner";
    static final String BASE_PACKAGE = "com.bloxbean.cardano.yaci.store";

    // What Jackson, Lombok and the stores create for collection-typed attributes. java.util.CollSer is the
    // serialized form of List.of/Set.of/Map.of.
    static final List<Class<?>> COLLECTIONS = List.of(ArrayList.class, HashSet.class, LinkedHashSet.class,
            TreeSet.class, HashMap.class, LinkedHashMap.class, TreeMap.class);
    static final String IMMUTABLE_COLLECTIONS_FORM = "java.util.CollSer";

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        if (!ClassUtils.isPresent(JSON_TYPE, classLoader)) {
            return;
        }
        hints.resources().registerPattern(CONFIGURATION);
        hints.reflection().registerType(TypeReference.of(CLONER), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                MemberCategory.INVOKE_PUBLIC_METHODS);

        COLLECTIONS.forEach(type -> hints.serialization().registerType(TypeReference.of(type)));
        hints.serialization().registerType(TypeReference.of(IMMUTABLE_COLLECTIONS_FORM));
        jsonAttributeTypes(classLoader).stream()
                .filter(type -> Serializable.class.isAssignableFrom(type) || type.isArray())
                .forEach(type -> hints.serialization().registerType(TypeReference.of(type)));
    }

    /**
     * The classes in the declared types of the entities' {@code @Type(JsonType.class)} attributes, generic arguments
     * and array components included: {@code Map<String, long[]>} gives Map, String, long[] and long.
     */
    static Set<Class<?>> jsonAttributeTypes(ClassLoader classLoader) {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.setResourceLoader(new DefaultResourceLoader(classLoader));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));

        Set<Class<?>> types = new LinkedHashSet<>();
        for (var candidate : scanner.findCandidateComponents(BASE_PACKAGE)) {
            Class<?> entity = ClassUtils.resolveClassName(candidate.getBeanClassName(), classLoader);
            for (Class<?> c = entity; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    Type type = field.getAnnotation(Type.class);
                    if (type != null && type.value().getName().equals(JSON_TYPE)) {
                        collect(field.getGenericType(), types);
                    }
                }
            }
        }
        return types;
    }

    private static void collect(java.lang.reflect.Type type, Set<Class<?>> types) {
        if (type instanceof Class<?> c) {
            if (types.add(c) && c.isArray()) {
                collect(c.getComponentType(), types);
            }
        } else if (type instanceof ParameterizedType p) {
            collect(p.getRawType(), types);
            for (var argument : p.getActualTypeArguments()) {
                collect(argument, types);
            }
        } else if (type instanceof GenericArrayType a) {
            collect(a.getGenericComponentType(), types);
        }
        // Wildcards and type variables: the concrete classes are not known here.
    }
}
