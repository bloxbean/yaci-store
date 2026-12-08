package com.bloxbean.cardano.yaci.store.common.aot;

import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.RegexPatternTypeFilter;

import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Registers the stores' jOOQ-generated POJOs and records for reflection in native images.
 * <p>
 * Each store generates jOOQ POJOs, records and DAOs ({@code <module>.jooq.tables.pojos/records/daos}). A generated
 * DAO's constructor asks jOOQ's {@code DefaultRecordMapper} for a mapper into its POJO, which finds the POJO's
 * constructors, setters and fields by reflection, and jOOQ creates records reflectively too. Without metadata the
 * native image shows none of them, the mapper fails with "No DefaultRecordMapper strategy applies", the DAO bean
 * cannot be created and the application does not start.
 * <p>
 * The classes are found by scanning the classpath during Spring AOT processing, so a new table needs no change here.
 */
public class JooqGeneratedClassesRuntimeHints implements RuntimeHintsRegistrar {

    static final String BASE_PACKAGE = "com.bloxbean.cardano.yaci.store";
    static final Pattern GENERATED = Pattern.compile(".*\\.jooq\\.tables\\.(pojos|records)\\.[^.]+");

    private static final MemberCategory[] MEMBERS = {
            MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
            MemberCategory.INVOKE_PUBLIC_METHODS,
            MemberCategory.INTROSPECT_DECLARED_METHODS,
            MemberCategory.ACCESS_DECLARED_FIELDS
    };

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        for (String className : generatedClasses(classLoader)) {
            hints.reflection().registerType(TypeReference.of(className), MEMBERS);
        }
    }

    static Set<String> generatedClasses(ClassLoader classLoader) {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.setResourceLoader(new org.springframework.core.io.DefaultResourceLoader(classLoader));
        scanner.addIncludeFilter(new RegexPatternTypeFilter(GENERATED));
        Set<String> classes = new TreeSet<>();
        scanner.findCandidateComponents(BASE_PACKAGE).forEach(candidate -> classes.add(candidate.getBeanClassName()));
        return classes;
    }
}
