package com.athena.architecture;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ArchitectureGuardrailTest {

    private static final Path BASELINE_PATH =
            Path.of("src/test/resources/architecture/legacy-cycle-edges-baseline.txt");
    private static final Path CROSS_MODULE_MAPPER_BASELINE_PATH =
            Path.of("src/test/resources/architecture/legacy-cross-module-mapper-baseline.txt");

    @Test
    void no_new_top_level_package_cycles() throws IOException {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("com.athena");

        Map<String, Set<String>> graph = buildTopLevelPackageGraph(classes);
        Set<String> actualCycleEdges = findCycleEdges(graph);

        if (Boolean.getBoolean("architecture.updateBaseline")) {
            Files.createDirectories(BASELINE_PATH.getParent());
            Files.write(BASELINE_PATH, actualCycleEdges, StandardCharsets.UTF_8);
            return;
        }

        Set<String> baseline = loadBaseline(BASELINE_PATH);
        Set<String> newCycleEdges = new TreeSet<>(actualCycleEdges);
        newCycleEdges.removeAll(baseline);

        assertTrue(
                newCycleEdges.isEmpty(),
                () ->
                        "发现新增的顶层包循环依赖边（共 "
                                + newCycleEdges.size()
                                + " 条），禁止引入新环路：\n"
                                + String.join("\n", newCycleEdges));
    }

    @Test
    void business_packages_must_not_depend_on_llm_provider_or_sdks() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("com.athena");

        List<String> violations = new ArrayList<>();
        for (JavaClass origin : classes) {
            String pkg = origin.getPackageName();
            if ("com.athena.llm".equals(pkg) || pkg.startsWith("com.athena.llm.")) {
                continue;
            }
            for (Dependency dep : origin.getDirectDependenciesFromSelf()) {
                String targetPkg = dep.getTargetClass().getPackageName();
                if ("com.athena.llm.provider".equals(targetPkg)
                        || targetPkg.startsWith("com.athena.llm.provider.")
                        || "com.openai".equals(targetPkg)
                        || targetPkg.startsWith("com.openai.")
                        || "com.anthropic".equals(targetPkg)
                        || targetPkg.startsWith("com.anthropic.")) {
                    violations.add(origin.getName() + " -> " + dep.getTargetClass().getName());
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                () ->
                        "com.athena.llm 之外的业务包禁止直接依赖 provider 实现或 OpenAI/Anthropic SDK：\n"
                                + String.join("\n", violations));
    }

    @Test
    void entities_must_not_declare_untyped_map_or_list_map_fields() {
        Set<String> allowedDynamicFields = Set.of(
                "com.athena.mcp.entity.McpToolEntity.inputSchema",
                "com.athena.mcp.entity.McpToolEntity.outputSchema",
                "com.athena.graph.checkpoint.entity.CheckpointWriteEntity.value",
                "com.athena.graph.store.GraphStoreItemEntity.value",
                "com.athena.graph.projection.ToolCallAuditEntity.proposedArguments",
                "com.athena.graph.projection.ToolCallAuditEntity.approvedArguments",
                "com.athena.graph.checkpoint.entity.InterruptTicketEntity.payload",
                "com.athena.graph.checkpoint.entity.InterruptTicketEntity.editableSchema",
                "com.athena.graph.checkpoint.entity.InterruptTicketEntity.decision",
                "com.athena.graph.checkpoint.entity.InterruptTicketActionEntity.editedPayload",
                "com.athena.eval.entity.EvalCheckpointSnapshotEntity.checkpointMetadata",
                "com.athena.eval.entity.EvalCheckpointSnapshotEntity.blobsBundle",
                "com.athena.graph.checkpoint.entity.CheckpointEntity.metadata",
                "com.athena.graph.checkpoint.entity.GraphRunEntity.metadata",
                "com.athena.graph.checkpoint.entity.GraphRunEntity.triggerPayload",
                "com.athena.graph.checkpoint.entity.GraphVersionEntity.uiLayout",
                "com.athena.graph.checkpoint.entity.ThreadBranchEntity.metadata",
                "com.athena.graph.projection.ConversationMessageViewEntity.metadata",
                "com.athena.graph.store.GraphStoreItemEntity.metadata");

        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("com.athena");

        List<String> violations = new ArrayList<>();
        for (JavaClass clazz : classes) {
            if (!clazz.isAnnotatedWith("com.baomidou.mybatisplus.annotation.TableName")) {
                continue;
            }
            for (var field : clazz.getFields()) {
                String fqName = clazz.getName() + "." + field.getName();
                if (allowedDynamicFields.contains(fqName)) {
                    continue;
                }
                String desc = field.getType().getName();
                if ("java.util.Map<java.lang.String, java.lang.Object>".equals(desc)
                        || "java.util.List<java.util.Map<java.lang.String, java.lang.Object>>".equals(desc)) {
                    violations.add(fqName + " : " + desc);
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                () -> "实体类新增了未类型化的 Map/List<Map> 字段：\n" + String.join("\n", violations));
    }

    @Test
    void unconditional_internal_beans_must_not_be_nullable_in_di_constructors() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("com.athena");

        Set<String> unconditionalBeans = new HashSet<>();
        for (JavaClass clazz : classes) {
            boolean isBean = clazz.isAnnotatedWith("org.springframework.stereotype.Service")
                    || clazz.isAnnotatedWith("org.springframework.stereotype.Component")
                    || clazz.isAnnotatedWith("org.apache.ibatis.annotations.Mapper");
            boolean isConditional = clazz.getAnnotations().stream()
                    .anyMatch(a -> {
                        String name = a.getRawType().getSimpleName();
                        return name.startsWith("Conditional") || "Profile".equals(name);
                    });
            if (isBean && !isConditional) {
                unconditionalBeans.add(clazz.getName());
                for (JavaClass iface : clazz.getAllRawInterfaces()) {
                    if (iface.getPackageName().startsWith("com.athena.")) {
                        unconditionalBeans.add(iface.getName());
                    }
                }
            }
        }

        List<String> violations = new ArrayList<>();
        for (JavaClass clazz : classes) {
            if (!clazz.isAnnotatedWith("org.springframework.stereotype.Service")
                    && !clazz.isAnnotatedWith("org.springframework.stereotype.Component")) {
                continue;
            }
            for (var ctor : clazz.getConstructors()) {
                boolean isDiCtor = ctor.isAnnotatedWith("org.springframework.beans.factory.annotation.Autowired")
                        || clazz.getConstructors().size() == 1;
                if (!isDiCtor) {
                    continue;
                }
                for (var param : ctor.getParameters()) {
                    if (param.isAnnotatedWith("org.springframework.lang.Nullable")
                            && unconditionalBeans.contains(param.getRawType().getName())) {
                        violations.add(clazz.getSimpleName() + " ctor param #" + param.getIndex()
                                + " : " + param.getRawType().getSimpleName());
                    }
                }
            }
            for (var method : clazz.getMethods()) {
                if (!method.isAnnotatedWith("org.springframework.beans.factory.annotation.Autowired")) {
                    continue;
                }
                boolean optionalAutowired = method.getAnnotations().stream()
                        .filter(a -> a.getRawType().getName()
                                .equals("org.springframework.beans.factory.annotation.Autowired"))
                        .anyMatch(a -> a.get("required").map(Boolean.FALSE::equals).orElse(false));
                for (var param : method.getParameters()) {
                    boolean nullableParam = param.isAnnotatedWith("org.springframework.lang.Nullable");
                    if ((optionalAutowired || nullableParam)
                            && unconditionalBeans.contains(param.getRawType().getName())) {
                        violations.add(clazz.getSimpleName() + "." + method.getName()
                                + " param #" + param.getIndex()
                                + " : " + param.getRawType().getSimpleName());
                    }
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                () -> "以下 DI 构造器或 @Autowired 方法参数引用了无条件注册的内部 Bean，禁止标注 @Nullable 或 required=false：\n"
                        + String.join("\n", violations));
    }

    @Test
    void no_new_cross_module_mapper_dependencies() throws IOException {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("com.athena");

        Set<String> actualEdges = new TreeSet<>();
        for (JavaClass origin : classes) {
            String fromMod = topLevelPackage(origin.getPackageName());
            if (fromMod == null) {
                continue;
            }
            for (Dependency dep : origin.getDirectDependenciesFromSelf()) {
                JavaClass target = dep.getTargetClass();
                String targetPkg = target.getPackageName();
                String toMod = topLevelPackage(targetPkg);
                if (toMod != null && !toMod.equals(fromMod)
                        && targetPkg.equals("com.athena." + toMod + ".mapper")) {
                    actualEdges.add(origin.getName() + " -> " + target.getName());
                }
            }
        }

        if (Boolean.getBoolean("architecture.updateBaseline")) {
            Files.createDirectories(CROSS_MODULE_MAPPER_BASELINE_PATH.getParent());
            Files.write(CROSS_MODULE_MAPPER_BASELINE_PATH, actualEdges, StandardCharsets.UTF_8);
            return;
        }

        Set<String> baseline = loadBaseline(CROSS_MODULE_MAPPER_BASELINE_PATH);
        Set<String> newEdges = new TreeSet<>(actualEdges);
        newEdges.removeAll(baseline);

        assertTrue(
                newEdges.isEmpty(),
                () ->
                        "发现新增的跨模块 Mapper 直接依赖（共 "
                                + newEdges.size()
                                + " 条），禁止绕过属主服务访问其他模块 Mapper：\n"
                                + String.join("\n", newEdges));
    }

    private static Map<String, Set<String>> buildTopLevelPackageGraph(JavaClasses classes) {
        Map<String, Set<String>> graph = new HashMap<>();
        for (JavaClass origin : classes) {
            String fromPkg = topLevelPackage(origin.getPackageName());
            if (fromPkg == null) {
                continue;
            }
            graph.computeIfAbsent(fromPkg, k -> new TreeSet<>());
            for (Dependency dep : origin.getDirectDependenciesFromSelf()) {
                String toPkg = topLevelPackage(dep.getTargetClass().getPackageName());
                if (toPkg != null && !toPkg.equals(fromPkg)) {
                    graph.get(fromPkg).add(toPkg);
                    graph.computeIfAbsent(toPkg, k -> new TreeSet<>());
                }
            }
        }
        return graph;
    }

    private static String topLevelPackage(String pkgName) {
        if (!pkgName.startsWith("com.athena.")) {
            return null;
        }
        String rest = pkgName.substring("com.athena.".length());
        int dot = rest.indexOf('.');
        return dot >= 0 ? rest.substring(0, dot) : rest;
    }

    private static Set<String> findCycleEdges(Map<String, Set<String>> graph) {
        List<Set<String>> sccs = computeSccs(graph);
        Set<String> cycleEdges = new TreeSet<>();
        for (Set<String> scc : sccs) {
            if (scc.size() <= 1) {
                continue;
            }
            for (String u : scc) {
                for (String v : graph.getOrDefault(u, Set.of())) {
                    if (scc.contains(v)) {
                        cycleEdges.add(u + " -> " + v);
                    }
                }
            }
        }
        return cycleEdges;
    }

    private static List<Set<String>> computeSccs(Map<String, Set<String>> graph) {
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> lowlink = new HashMap<>();
        Deque<String> stack = new ArrayDeque<>();
        Set<String> onStack = new HashSet<>();
        List<Set<String>> result = new ArrayList<>();
        int[] currentIndex = {0};

        for (String node : new TreeSet<>(graph.keySet())) {
            if (!index.containsKey(node)) {
                strongConnect(node, graph, index, lowlink, stack, onStack, result, currentIndex);
            }
        }
        return result;
    }

    private static void strongConnect(
            String v,
            Map<String, Set<String>> graph,
            Map<String, Integer> index,
            Map<String, Integer> lowlink,
            Deque<String> stack,
            Set<String> onStack,
            List<Set<String>> result,
            int[] currentIndex) {
        index.put(v, currentIndex[0]);
        lowlink.put(v, currentIndex[0]);
        currentIndex[0]++;
        stack.push(v);
        onStack.add(v);

        for (String w : graph.getOrDefault(v, Set.of())) {
            if (!index.containsKey(w)) {
                strongConnect(w, graph, index, lowlink, stack, onStack, result, currentIndex);
                lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
            } else if (onStack.contains(w)) {
                lowlink.put(v, Math.min(lowlink.get(v), index.get(w)));
            }
        }

        if (lowlink.get(v).equals(index.get(v))) {
            Set<String> component = new TreeSet<>();
            while (true) {
                String w = stack.pop();
                onStack.remove(w);
                component.add(w);
                if (w.equals(v)) {
                    break;
                }
            }
            result.add(component);
        }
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
