package com.bloxbean.cardano.yaci.store.common.aot;

import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.type.ClassMetadata;
import org.springframework.util.ClassUtils;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Registers the generated MapStruct implementations for native images.
 * <p>
 * A mapper used through {@code Mappers.getMapper(X.class)} (the {@code INSTANCE} fields) is found by name -
 * {@code XImpl}, and {@code XImpl_} behind a {@code @DecoratedWith} decorator - and created reflectively. Without
 * metadata the class is missing from the image: the mapper interface fails to initialise with "Cannot find
 * implementation for ...", and the native sync stopped at block 146 (the first protocol parameter update).
 * <p>
 * The mappers under {@value #BASE_PACKAGE} are found during Spring AOT processing, so a new mapper needs no change
 * here.
 */
public class MapStructRuntimeHints implements RuntimeHintsRegistrar {

    static final String BASE_PACKAGE = "com.bloxbean.cardano.yaci.store";
    static final String MAPPER = "org.mapstruct.Mapper";

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        for (String implementation : implementations(classLoader)) {
            hints.reflection().registerType(TypeReference.of(implementation),
                    MemberCategory.INVOKE_DECLARED_CONSTRUCTORS);
        }
    }

    /**
     * The generated implementation classes: {@code XImpl} (and {@code XImpl_} behind a decorator) that implements or
     * extends {@code X}. Matched by MapStruct's naming rather than by {@code @Mapper}, whose CLASS retention keeps it
     * out of classpath scanning.
     */
    static Set<String> implementations(ClassLoader classLoader) {
        Set<String> implementations = new TreeSet<>();
        if (!ClassUtils.isPresent(MAPPER, classLoader)) {
            return implementations;
        }
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.setResourceLoader(new DefaultResourceLoader(classLoader));
        scanner.addIncludeFilter((reader, factory) -> {
            ClassMetadata type = reader.getClassMetadata();
            String name = type.getClassName();
            String mapper = mapperOf(name);
            if (mapper == null || name.contains("$")) {
                return false;
            }
            // XImpl_ implements X; behind @DecoratedWith, XImpl extends the decorator and XImpl_ exists beside it.
            return mapper.equals(type.getSuperClassName()) || List.of(type.getInterfaceNames()).contains(mapper)
                    || (name.endsWith("Impl") && ClassUtils.isPresent(name + "_", classLoader));
        });
        scanner.findCandidateComponents(BASE_PACKAGE).forEach(c -> implementations.add(c.getBeanClassName()));
        return implementations;
    }

    private static String mapperOf(String className) {
        if (className.endsWith("Impl_")) {
            return className.substring(0, className.length() - "Impl_".length());
        }
        if (className.endsWith("Impl")) {
            return className.substring(0, className.length() - "Impl".length());
        }
        return null;
    }
}
