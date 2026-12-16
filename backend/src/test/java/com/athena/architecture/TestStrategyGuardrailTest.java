package com.athena.architecture;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class TestStrategyGuardrailTest {

    private static final Path BASELINE_PATH =
            Path.of("src/test/resources/architecture/legacy-mock-tests-baseline.txt");

    @Test
    void no_new_mock_frameworks_in_tests() throws IOException {
        JavaClasses classes = new ClassFileImporter().importPackages("com.athena");

        Set<String> actualMockUsers = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            if (javaClass.getPackageName().startsWith("com.athena.architecture")) {
                continue;
            }
            if (usesMockFramework(javaClass)) {
                actualMockUsers.add(topLevelClassName(javaClass.getName()));
            }
        }

        if (Boolean.getBoolean("architecture.updateBaseline")) {
            Files.createDirectories(BASELINE_PATH.getParent());
            Files.write(BASELINE_PATH, actualMockUsers, StandardCharsets.UTF_8);
            return;
        }

        Set<String> baseline = loadBaseline(BASELINE_PATH);
        Set<String> newMockTests = new TreeSet<>(actualMockUsers);
        newMockTests.removeAll(baseline);

        assertTrue(
                newMockTests.isEmpty(),
                () ->
                        "发现新增使用 Mockito / MockWebServer / java.lang.reflect.Proxy 的测试类（共 "
                                + newMockTests.size()
                                + " 个），请改用无 Mock 集成测试：\n"
                                + String.join("\n", newMockTests));
    }

    private static boolean usesMockFramework(JavaClass javaClass) {
        for (Dependency dep : javaClass.getDirectDependenciesFromSelf()) {
            String targetName = dep.getTargetClass().getName();
            String targetPkg = dep.getTargetClass().getPackageName();
            if (targetPkg.startsWith("org.mockito")
                    || targetPkg.startsWith("okhttp3.mockwebserver")
                    || "java.lang.reflect.Proxy".equals(targetName)) {
                return true;
            }
        }
        return false;
    }

    private static String topLevelClassName(String className) {
        int dollar = className.indexOf('$');
        return dollar >= 0 ? className.substring(0, dollar) : className;
    }

    private static Set<String> loadBaseline(Path path) throws IOException {
        if (!Files.exists(path)) {
            return Set.of();
        }
        return Files.readAllLines(path, StandardCharsets.UTF_8).stream()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
