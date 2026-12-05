package com.example.repolens.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.repolens.dto.AnalysisResult;
import com.example.repolens.dto.GraphResult;
import com.example.repolens.dto.ParsedCode.ClassInfo;
import com.example.repolens.dto.ParsedCode.MethodInfo;
import com.example.repolens.dto.RiskResult.Issue;

import tools.jackson.databind.ObjectMapper;

/**
 * The fact-checked report.
 *
 *  1. Java collects the facts: counts, layers, hotspots, cycles, the most complex methods, ...
 *  2. Gemini writes a short report from those facts only.
 *  3. FactChecker removes every sentence that names a class that doesn't exist or uses a number
 *     that isn't in the facts. The removed sentences are kept in the report, so the page can say what was dropped.
 *
 * Without a Gemini key (or if Gemini fails) the report is written from templates, using the same facts.
 */
@Service
public class ReportService {

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    private static final String SYSTEM = """
            You write short, plain-English reports about Java codebases for developers who are new to them.
            Use ONLY the facts in the JSON you are given. Every number you write must appear in the facts.
            Write class names exactly as they appear in the facts, wrapped in backticks, e.g. `OwnerController`.
            Do not guess what code does beyond what the facts say. No marketing language.
            Answer with JSON only, in this shape:
            {"summary": "2-3 sentences", "architecture": "3-5 sentences about layers, packages and structure",
             "risks": ["1 sentence per risk, 2-5 items, most important first"],
             "whereToStart": "2-3 sentences on which classes to read first and why"}
            """;

    private final GeminiClient gemini;
    private final ObjectMapper objectMapper;

    public ReportService(GeminiClient gemini, ObjectMapper objectMapper) {
        this.gemini = gemini;
        this.objectMapper = objectMapper;
    }

    /** Returns the report as JSON text. Never throws: falls back to the template report. */
    public String generate(AnalysisResult result, String ownerRepo, String branch) {
        Map<String, Object> facts = facts(result, ownerRepo, branch);
        String factsJson = objectMapper.writeValueAsString(facts);

        Map<String, Object> report = null;
        if (gemini.enabled()) {
            try {
                report = aiReport(result, facts, factsJson);
            } catch (RuntimeException e) {
                log.warn("AI report failed for {}, using the template: {}", ownerRepo, e.getMessage());
            }
        }
        if (report == null) {
            report = templateReport(facts);
        }
        report.put("facts", facts);
        report.put("generatedAt", Instant.now().toString());
        return objectMapper.writeValueAsString(report);
    }

    // ---------------------------------------------------------------- AI report

    @SuppressWarnings("unchecked")
    private Map<String, Object> aiReport(AnalysisResult result, Map<String, Object> facts, String factsJson) {
        String text = gemini.generate(SYSTEM, "Facts:\n" + factsJson, true);
        Map<String, Object> raw = objectMapper.readValue(stripCodeFence(text), Map.class);

        FactChecker checker = new FactChecker(knownIdentifiers(result, facts), FactChecker.numbersIn(factsJson));
        List<String> removed = new ArrayList<>();

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("source", "gemini");
        report.put("model", gemini.model());
        for (String field : List.of("summary", "architecture", "whereToStart")) {
            FactChecker.Result checked = checker.check(String.valueOf(raw.getOrDefault(field, "")));
            report.put(field, checked.text());
            removed.addAll(checked.removed());
        }
        List<String> risks = new ArrayList<>();
        if (raw.get("risks") instanceof List<?> list) {
            for (Object item : list) {
                String risk = String.valueOf(item);
                if (checker.passes(risk)) risks.add(risk); else removed.add(risk);
            }
        }
        report.put("risks", risks);
        report.put("removedClaims", removed);

        // If checking removed nearly everything, the template is more useful
        if (String.valueOf(report.get("summary")).isBlank() && risks.isEmpty()) {
            Map<String, Object> fallback = templateReport(facts);
            fallback.put("removedClaims", removed);
            return fallback;
        }
        return report;
    }

    private static String stripCodeFence(String text) {
        String t = text.trim();
        if (t.startsWith("```")) {
            t = t.replaceFirst("^```[a-zA-Z]*\\s*", "");
            int end = t.lastIndexOf("```");
            if (end >= 0) t = t.substring(0, end);
        }
        return t.trim();
    }

    private static Set<String> knownIdentifiers(AnalysisResult result, Map<String, Object> facts) {
        Set<String> known = new HashSet<>();
        for (ClassInfo c : result.parsed().classes()) {
            known.add(c.simpleName());
            FactChecker.addIdentifiers(known, c.qualifiedName());
            FactChecker.addIdentifiers(known, c.filePath());
            known.addAll(c.annotations());
            for (MethodInfo m : c.methods()) {
                FactChecker.addIdentifiers(known, m.signature());
            }
        }
        FactChecker.addIdentifiers(known, String.valueOf(facts.get("repo")));
        FactChecker.addIdentifiers(known, String.valueOf(facts.get("branch")));
        return known;
    }

    // ---------------------------------------------------------------- facts

    private Map<String, Object> facts(AnalysisResult result, String ownerRepo, String branch) {
        List<ClassInfo> production = result.parsed().classes().stream().filter(c -> !c.test()).toList();
        GraphResult graph = result.graph();
        Map<String, String> layers = new HashMap<>();
        graph.nodes().forEach(n -> layers.put(n.qualifiedName(), n.layer()));
        Map<String, ClassInfo> byName = new HashMap<>();
        result.parsed().classes().forEach(c -> byName.put(c.qualifiedName(), c));

        Map<String, Object> f = new LinkedHashMap<>();
        f.put("repo", ownerRepo);
        f.put("branch", branch);
        f.put("grade", result.risk().grade());

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("javaFiles", result.parsed().javaFileCount());
        counts.put("classes", production.size());
        counts.put("testClasses", result.parsed().classes().size() - production.size());
        counts.put("methods", production.stream().mapToInt(c -> c.methods().size()).sum());
        counts.put("httpEndpoints", production.stream().mapToInt(c -> c.endpoints().size()).sum());
        counts.put("circularDependencies", graph.cycles().size());
        counts.put("layerViolations", graph.violations().size());
        counts.put("hotspots", result.risk().count("HOTSPOT"));
        counts.put("classesWithoutTests", result.risk().count("TEST_GAP"));
        counts.put("possiblyUnusedClasses", result.risk().count("DEAD_CODE"));
        counts.put("complexMethods", result.risk().count("COMPLEX_METHOD"));
        counts.put("commitsScanned", result.history().commitsScanned());
        counts.put("authors", result.history().authorCount());
        result.risk().metrics().stream()
                .filter(m -> m.targetType().equals("PROJECT") && m.name().equals("bus_factor"))
                .findFirst()
                .ifPresent(m -> counts.put("busFactor", (int) m.value()));
        f.put("counts", counts);

        Map<String, Long> layerCounts = production.stream()
                .collect(Collectors.groupingBy(c -> layers.getOrDefault(c.qualifiedName(), c.layer()),
                        TreeMap::new, Collectors.counting()));
        f.put("classesPerLayer", layerCounts);

        Map<String, Long> packages = production.stream()
                .collect(Collectors.groupingBy(ClassInfo::packageName, Collectors.counting()));
        f.put("largestPackages", packages.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(6)
                .map(e -> Map.of("package", e.getKey().isEmpty() ? "(default)" : e.getKey(), "classes", e.getValue()))
                .toList());

        production.stream()
                .filter(c -> c.annotations().contains("SpringBootApplication"))
                .findFirst()
                .ifPresent(c -> f.put("mainClass", c.simpleName()));

        f.put("topHotspots", result.risk().findings().stream()
                .filter(i -> i.type().equals("HOTSPOT"))
                .limit(5)
                .map(i -> hotspotFact(i))
                .toList());

        f.put("circularDependencies", graph.cycles().stream().limit(5)
                .map(cycle -> cycle.stream().map(q -> byName.get(q).simpleName()).toList())
                .toList());

        f.put("layerViolations", graph.violations().stream().limit(5).map(GraphResult.Violation::message).toList());

        List<Map<String, Object>> complex = new ArrayList<>();
        production.stream()
                .flatMap(c -> c.methods().stream().map(m -> Map.entry(c, m)))
                .sorted(Comparator.comparingInt((Map.Entry<ClassInfo, MethodInfo> e) -> e.getValue().complexity()).reversed())
                .limit(5)
                .forEach(e -> complex.add(Map.of(
                        "method", e.getKey().simpleName() + "." + e.getValue().name(),
                        "complexity", e.getValue().complexity(),
                        "lines", e.getValue().lineCount())));
        f.put("mostComplexMethods", complex);

        f.put("largestClasses", production.stream()
                .sorted(Comparator.comparingInt(ClassInfo::lineCount).reversed())
                .limit(5)
                .map(c -> Map.of("class", c.simpleName(), "lines", c.lineCount(), "methods", c.methods().size()))
                .toList());

        f.put("sampleEndpoints", production.stream()
                .flatMap(c -> c.endpoints().stream().map(e -> e.httpMethod() + " " + e.path() + " -> " + c.simpleName()))
                .limit(10)
                .toList());

        f.put("readingOrderStart", graph.readingOrder().stream()
                .limit(6)
                .map(s -> s.classes().stream().map(q -> byName.get(q).simpleName()).collect(Collectors.joining(" + ")))
                .toList());

        f.put("classesWithoutTests", result.risk().findings().stream()
                .filter(i -> i.type().equals("TEST_GAP"))
                .limit(5)
                .map(i -> i.message().split(" ")[0])
                .toList());
        return f;
    }

    private static Map<String, Object> hotspotFact(Issue issue) {
        Map<String, Object> h = new LinkedHashMap<>();
        Map<String, Object> d = issue.details();
        h.put("class", d.getOrDefault("class", issue.message().split(" ")[0]));
        h.put("changes", d.get("changes"));
        h.put("complexity", d.get("complexity"));
        h.put("lines", d.get("lines"));
        h.put("authors", d.get("authors"));
        return h;
    }

    // ---------------------------------------------------------------- template report

    @SuppressWarnings("unchecked")
    private Map<String, Object> templateReport(Map<String, Object> f) {
        Map<String, Object> c = (Map<String, Object>) f.get("counts");
        Map<String, Long> layers = (Map<String, Long>) f.get("classesPerLayer");
        List<Map<String, Object>> packages = (List<Map<String, Object>>) f.get("largestPackages");
        List<Map<String, Object>> hotspots = (List<Map<String, Object>>) f.get("topHotspots");
        List<List<String>> cycles = (List<List<String>>) f.get("circularDependencies");
        List<String> violations = (List<String>) f.get("layerViolations");
        List<Map<String, Object>> complex = (List<Map<String, Object>>) f.get("mostComplexMethods");
        List<String> reading = (List<String>) f.get("readingOrderStart");

        String summary = f.get("repo") + " has " + c.get("classes") + " classes and " + c.get("httpEndpoints")
                + " HTTP endpoints. RepoLens gives it a " + f.get("grade") + ", with "
                + plural(c.get("circularDependencies"), "circular dependency", "circular dependencies") + " and "
                + plural(c.get("hotspots"), "hotspot", "hotspots") + ".";

        StringBuilder arch = new StringBuilder();
        List<String> layerParts = new ArrayList<>();
        for (String layer : List.of("CONTROLLER", "SERVICE", "REPOSITORY", "ENTITY", "COMPONENT", "CONFIG")) {
            Long n = layers.get(layer);
            if (n != null && n > 0) layerParts.add(n + " " + layerName(layer, n));
        }
        if (!layerParts.isEmpty()) {
            arch.append("The code is organized in layers: ").append(String.join(", ", layerParts)).append(". ");
        }
        if (!layers.containsKey("SERVICE") && layers.containsKey("CONTROLLER")) {
            arch.append("There is no separate service layer, so controllers work with repositories directly. ");
        }
        if (!packages.isEmpty()) {
            arch.append("The largest packages are ")
                    .append(packages.stream().limit(3).map(p -> p.get("package") + " (" + p.get("classes") + ")")
                            .collect(Collectors.joining(", ")))
                    .append(". ");
        }
        if (f.containsKey("mainClass")) {
            arch.append("The application starts in `").append(f.get("mainClass")).append("`.");
        }

        List<String> risks = new ArrayList<>();
        for (Map<String, Object> h : hotspots.stream().limit(3).toList()) {
            risks.add("`" + h.get("class") + "` is a hotspot: it changed " + h.get("changes")
                    + " times and has complexity " + h.get("complexity") + ".");
        }
        for (List<String> cycle : cycles.stream().limit(2).toList()) {
            risks.add(cycle.stream().map(s -> "`" + s + "`").collect(Collectors.joining(", "))
                    + " depend on each other in a cycle, so none of them can change without affecting the others.");
        }
        violations.stream().limit(2).forEach(risks::add);
        if (!complex.isEmpty() && ((Number) complex.get(0).get("complexity")).intValue() >= 15) {
            Map<String, Object> m = complex.get(0);
            risks.add("`" + m.get("method") + "` has complexity " + m.get("complexity") + ", the highest in the project.");
        }
        Object gaps = c.get("classesWithoutTests");
        if (gaps instanceof Number n && n.intValue() > 0) {
            risks.add(plural(n, "important class has", "important classes have") + " no matching test.");
        }
        if (risks.isEmpty()) {
            risks.add("No hotspots, cycles or layer violations were found.");
        }

        String start = reading.isEmpty()
                ? "Start with the controllers to see what the application does."
                : "Read the classes in dependency order, starting with "
                        + reading.stream().limit(4).map(s -> "`" + s + "`").collect(Collectors.joining(", "))
                        + ". The Reading order list shows every class with the reason it's there.";

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("source", "template");
        report.put("summary", summary);
        report.put("architecture", arch.toString().trim());
        report.put("risks", risks);
        report.put("whereToStart", start);
        report.put("removedClaims", List.of());
        return report;
    }

    private static String plural(Object count, String one, String many) {
        long n = count instanceof Number num ? num.longValue() : 0;
        return n + " " + (n == 1 ? one : many);
    }

    private static String layerName(String layer, long n) {
        String name = switch (layer) {
            case "CONTROLLER" -> "controller";
            case "SERVICE" -> "service";
            case "REPOSITORY" -> "repository";
            case "ENTITY" -> "entity";
            case "COMPONENT" -> "component";
            default -> "configuration class";
        };
        if (n == 1) return name;
        if (name.endsWith("y")) return name.substring(0, name.length() - 1) + "ies";
        if (name.endsWith("ss")) return name + "es";
        return name + "s";
    }
}
