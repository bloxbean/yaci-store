package com.bloxbean.cardano.yaci.store.common.aot;

import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.util.ClassUtils;

import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Lets Jackson write yaci's Cardano model in native images.
 * <p>
 * The stores keep parts of yaci's model as JSON - a governance proposal's action, for example, goes through
 * {@code ObjectMapper.valueToTree}. Jackson reads those classes by reflection and creates the custom serializers they
 * name ({@code @JsonSerialize(using = ...)}) through their no-arg constructors. Without metadata the native sync
 * stopped at the first committee update (preprod block 3,006,172): "UnsignedLongJsonSerializer has no default
 * (no arg) constructor".
 * <ul>
 *     <li>the constructors of every Jackson (de)serializer and key (de)serializer under {@value #BASE_PACKAGE} - yaci,
 *     cardano-client-lib and Yaci Store</li>
 *     <li>binding metadata (properties, nested types) for yaci's governance model, whose actions are stored as JSON</li>
 * </ul>
 * Both are found during Spring AOT processing, so a new serializer or action type needs no change here.
 */
public class JacksonRuntimeHints implements RuntimeHintsRegistrar {

    static final String BASE_PACKAGE = "com.bloxbean.cardano";
    static final String GOVERNANCE_MODEL = "com.bloxbean.cardano.yaci.core.model.governance";
    static final String[] JACKSON_HANDLERS = {
            "com.fasterxml.jackson.databind.JsonSerializer",
            "com.fasterxml.jackson.databind.JsonDeserializer",
            "com.fasterxml.jackson.databind.KeyDeserializer"
    };

    private final BindingReflectionHintsRegistrar bindingRegistrar = new BindingReflectionHintsRegistrar();

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        if (!ClassUtils.isPresent(JACKSON_HANDLERS[0], classLoader)) {
            return;
        }
        for (String handler : jacksonHandlers(classLoader)) {
            hints.reflection().registerType(TypeReference.of(handler), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS);
        }
        for (String model : governanceModel(classLoader)) {
            bindingRegistrar.registerReflectionHints(hints.reflection(),
                    ClassUtils.resolveClassName(model, classLoader));
        }
    }

    /** Concrete Jackson (de)serializers and key deserializers under {@value #BASE_PACKAGE}. */
    static Set<String> jacksonHandlers(ClassLoader classLoader) {
        var scanner = scanner(classLoader);
        for (String handler : JACKSON_HANDLERS) {
            if (ClassUtils.isPresent(handler, classLoader)) {
                scanner.addIncludeFilter(new AssignableTypeFilter(ClassUtils.resolveClassName(handler, classLoader)));
            }
        }
        return names(scanner.findCandidateComponents(BASE_PACKAGE));
    }

    /** Every class of yaci's governance model, actions included. */
    static Set<String> governanceModel(ClassLoader classLoader) {
        var scanner = scanner(classLoader);
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(Pattern.quote(GOVERNANCE_MODEL) + "\\..*")));
        return names(scanner.findCandidateComponents(GOVERNANCE_MODEL));
    }

    private static ClassPathScanningCandidateComponentProvider scanner(ClassLoader classLoader) {
        var scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(
                    org.springframework.beans.factory.annotation.AnnotatedBeanDefinition definition) {
                // concrete classes and enums; nested classes too (Lombok builders are harmless)
                return definition.getMetadata().isConcrete();
            }
        };
        scanner.setResourceLoader(new DefaultResourceLoader(classLoader));
        return scanner;
    }

    private static Set<String> names(Set<BeanDefinition> candidates) {
        Set<String> names = new TreeSet<>();
        candidates.forEach(candidate -> names.add(candidate.getBeanClassName()));
        return names;
    }
}
