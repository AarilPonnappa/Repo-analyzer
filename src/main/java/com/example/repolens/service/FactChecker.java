package com.example.repolens.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks AI-written text against what the analysis actually found.
 *
 * The text is split into sentences. A sentence is removed if it mentions
 *  - a class, method or file name that doesn't exist in the repo, or
 *  - a number that isn't one of the facts Gemini was given, or any percentage (the facts contain none).
 *
 * It can't check the meaning of a sentence, but every name and number that reaches the reader is real.
 */
public final class FactChecker {

    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.!?])\\s+(?=[A-Z`\"(*\\[])");
    private static final Pattern BACKTICKS = Pattern.compile("`([^`\\n]{1,160})`");
    private static final Pattern CAMEL_CASE = Pattern.compile("\\b[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+\\b");
    private static final Pattern JAVA_FILE = Pattern.compile("\\b([A-Za-z0-9_]+)\\.java\\b");
    private static final Pattern METHOD_CALL = Pattern.compile("\\b([a-z][A-Za-z0-9_]*)\\(\\)");
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w./#{-])(\\d+(?:[.,]\\d+)?)(?![\\w/}])");
    private static final Pattern PERCENT = Pattern.compile("\\d+(?:[.,]\\d+)?\\s*(?:%|percent\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    // Technology names that look like class names but aren't claims about the repo
    private static final Set<String> COMMON = Set.of(
            "RepoLens", "GitHub", "JavaScript", "TypeScript", "PostgreSQL", "MySQL", "MariaDB", "MongoDB", "NoSQL",
            "JavaParser", "JUnit", "OAuth", "SpringBoot", "WebMvc", "WebFlux", "OpenAPI", "GraphQL", "JSON", "YAML",
            "RestController", "Controller", "Service", "Repository", "Component", "Configuration", "Entity",
            "SpringBootApplication", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping",
            "RequestMapping", "RequestBody", "PathVariable", "RequestParam", "ResponseBody", "Autowired",
            "Transactional", "ControllerAdvice", "ExceptionHandler", "ModelAttribute", "InitBinder", "Valid",
            "JpaRepository", "CrudRepository", "PagingAndSortingRepository", "ListCrudRepository", "Page", "Pageable",
            "ResponseEntity", "HttpStatus", "BindingResult", "RedirectAttributes", "ModelMap", "Model", "Optional",
            "String", "Integer", "Long", "List", "Map", "Set", "Object", "Boolean", "LocalDate", "LocalDateTime",
            "Thymeleaf", "Hibernate", "Lombok", "Gradle", "Maven", "Docker", "Kubernetes", "Redis", "Kafka", "RabbitMQ",
            "MockMvc", "Mockito", "AssertJ", "Testcontainers", "WireMock", "IntelliJ", "DataSource", "EntityManager",
            "JdbcTemplate", "RestTemplate", "RestClient", "WebClient", "ObjectMapper", "Jackson", "SpringData");

    // Words inside backticks that aren't identifiers from the repo (keywords, types, HTTP verbs)
    private static final Set<String> CODE_WORDS = Set.of(
            "public", "private", "protected", "static", "final", "void", "new", "null", "true", "false", "return",
            "class", "interface", "enum", "record", "extends", "implements", "this", "super", "int", "long",
            "double", "float", "boolean", "char", "byte", "short", "var", "if", "else", "for", "while", "try",
            "catch", "throw", "throws", "import", "package", "GET", "POST", "PUT", "DELETE", "PATCH", "HTTP",
            "id", "java", "src", "main", "test", "com", "org", "net", "io");

    public record Result(String text, List<String> removed) {}

    private final Set<String> knownIdentifiers;
    private final Set<String> allowedNumbers;

    /**
     * @param knownIdentifiers every class, method, field, file and package name that exists in the repo
     * @param allowedNumbers   every number that appears in the facts given to the model
     */
    public FactChecker(Set<String> knownIdentifiers, Set<String> allowedNumbers) {
        this.knownIdentifiers = knownIdentifiers;
        this.allowedNumbers = allowedNumbers;
    }

    /** Returns the text with unverifiable sentences removed, and the removed sentences. */
    public Result check(String text) {
        if (text == null || text.isBlank()) {
            return new Result("", List.of());
        }
        List<String> kept = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (String sentence : SENTENCE_SPLIT.split(text.trim())) {
            if (problems(sentence).isEmpty()) {
                kept.add(sentence);
            } else {
                removed.add(sentence);
            }
        }
        return new Result(String.join(" ", kept), removed);
    }

    /** True if the whole text passes. */
    public boolean passes(String text) {
        return problems(text).isEmpty();
    }

    /** Names and numbers in the text that couldn't be verified. */
    public Set<String> problems(String text) {
        Set<String> unknown = new LinkedHashSet<>();

        Matcher m = BACKTICKS.matcher(text);
        while (m.find()) {
            if (!codeSpanKnown(m.group(1))) unknown.add(m.group(1));
        }
        String withoutCode = BACKTICKS.matcher(text).replaceAll(" ");

        m = CAMEL_CASE.matcher(withoutCode);
        while (m.find()) {
            String word = m.group();
            if (!knownIdentifiers.contains(word) && !COMMON.contains(word)) unknown.add(word);
        }
        m = JAVA_FILE.matcher(withoutCode);
        while (m.find()) {
            if (!knownIdentifiers.contains(m.group(1))) unknown.add(m.group());
        }
        m = METHOD_CALL.matcher(withoutCode);
        while (m.find()) {
            if (!knownIdentifiers.contains(m.group(1))) unknown.add(m.group());
        }
        m = NUMBER.matcher(withoutCode);
        while (m.find()) {
            String n = normalizeNumber(m.group(1));
            if (!allowedNumbers.contains(n)) unknown.add(m.group(1));
        }
        // Percentages are never in the facts, so a percentage is always the model's own calculation
        m = PERCENT.matcher(withoutCode);
        while (m.find()) {
            unknown.add(m.group());
        }
        return unknown;
    }

    /** A code span is known if every identifier in it exists in the repo (or is a keyword or common type). */
    public boolean codeSpanKnown(String span) {
        String s = span.trim();
        if (s.startsWith("@")) s = s.substring(1);
        if (s.startsWith("/")) return true;               // a URL path like /owners/{id}
        Matcher id = IDENTIFIER.matcher(s);
        boolean any = false;
        while (id.find()) {
            String token = id.group();
            any = true;
            if (CODE_WORDS.contains(token) || COMMON.contains(token)) continue;
            if (token.length() <= 2) continue;
            if (!knownIdentifiers.contains(token)) return false;
        }
        return any || !s.isEmpty();
    }

    // ---------------------------------------------------------------- helpers for building the sets

    /** All numbers that appear anywhere in the facts text, normalized. */
    public static Set<String> numbersIn(String factsText) {
        Set<String> numbers = new HashSet<>();
        Matcher m = Pattern.compile("\\d+(?:\\.\\d+)?").matcher(factsText);
        while (m.find()) {
            numbers.add(normalizeNumber(m.group()));
        }
        return numbers;
    }

    /** Splits qualified names, paths and signatures into identifiers. */
    public static void addIdentifiers(Set<String> into, String text) {
        if (text == null) return;
        Matcher id = IDENTIFIER.matcher(text);
        while (id.find()) {
            into.add(id.group());
        }
    }

    // "12", "12.0" and "12,000" all become comparable
    static String normalizeNumber(String raw) {
        String n = raw.replace(",", "");
        if (n.contains(".")) {
            n = n.replaceAll("0+$", "");
            if (n.endsWith(".")) n = n.substring(0, n.length() - 1);
        }
        return n;
    }
}
