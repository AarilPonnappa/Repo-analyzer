package com.example.repolens.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.repolens.dto.AnalysisViews.ExplanationView;
import com.example.repolens.dto.TraceNode;
import com.example.repolens.model.ApiEndpoint;

import tools.jackson.databind.ObjectMapper;

/**
 * Explains a traced request flow in plain English.
 * Gemini only sees the trace, and the explanation is fact-checked against the class and method
 * names in that trace. The result is saved, so each endpoint is explained once.
 */
@Service
public class ExplainService {

    private static final Logger log = LoggerFactory.getLogger(ExplainService.class);

    private static final String SYSTEM = """
            You explain what happens inside a Java web application when one HTTP endpoint is called.
            You get the call trace that static analysis found: each line is a method call, indented under its caller.
            Lines marked (library) are provided by a framework such as Spring Data.
            Write 3-5 plain sentences that walk through the steps in order.
            Name classes and methods exactly as in the trace, wrapped in backticks, e.g. `OwnerController.showOwner()`.
            Only describe calls that are in the trace. Don't guess at business rules the trace doesn't show.
            """;

    private final GeminiClient gemini;
    private final AnalysisStorageService storage;
    private final ObjectMapper objectMapper;

    public ExplainService(GeminiClient gemini, AnalysisStorageService storage, ObjectMapper objectMapper) {
        this.gemini = gemini;
        this.storage = storage;
        this.objectMapper = objectMapper;
    }

    public ExplanationView explain(ApiEndpoint endpoint) {
        if (endpoint.getExplanation() != null) {
            return objectMapper.readValue(endpoint.getExplanation(), ExplanationView.class);
        }
        if (endpoint.getTrace() == null) {
            return new ExplanationView("No call trace was found for this endpoint.", "template", List.of());
        }
        TraceNode trace = objectMapper.readValue(endpoint.getTrace(), TraceNode.class);
        String request = endpoint.getHttpMethod() + " " + endpoint.getPath();

        ExplanationView view = null;
        if (gemini.enabled()) {
            try {
                view = aiExplanation(request, trace);
            } catch (RuntimeException e) {
                log.warn("Explanation failed for {}: {}", request, e.getMessage());
            }
        }
        if (view == null) {
            view = new ExplanationView(templateExplanation(request, trace), "template", List.of());
        }
        // Only AI explanations are saved; a template one is cheap and may be replaced once a key is set
        if (!"template".equals(view.source())) {
            storage.saveExplanation(endpoint.getId(), objectMapper.writeValueAsString(view));
        }
        return view;
    }

    private ExplanationView aiExplanation(String request, TraceNode trace) {
        StringBuilder text = new StringBuilder("Request: ").append(request).append('\n');
        Set<String> known = new HashSet<>();
        render(trace, 0, text, known);

        String answer = gemini.generate(SYSTEM, text.toString(), false);
        FactChecker checker = new FactChecker(known, FactChecker.numbersIn(text.toString()));
        FactChecker.Result checked = checker.check(answer);
        if (checked.text().isBlank()) {
            return null;
        }
        return new ExplanationView(checked.text(), "gemini", checked.removed());
    }

    private static void render(TraceNode node, int depth, StringBuilder out, Set<String> known) {
        out.append("  ".repeat(depth)).append(node.simpleClassName()).append('.').append(node.method());
        if (node.external()) out.append(" (library)");
        else if (node.layer() != null) out.append(" [").append(node.layer().toLowerCase()).append(']');
        if (node.truncated()) out.append(" (trace stops here)");
        out.append('\n');
        known.add(node.simpleClassName());
        FactChecker.addIdentifiers(known, node.className());
        FactChecker.addIdentifiers(known, node.method());
        for (TraceNode child : node.children()) {
            render(child, depth + 1, out, known);
        }
    }

    // ---------------------------------------------------------------- template

    String templateExplanation(String request, TraceNode root) {
        List<String> sentences = new ArrayList<>();
        sentences.add("`" + request + "` is handled by `" + name(root) + "`.");
        if (root.children().isEmpty()) {
            sentences.add("It doesn't call any other code in the repository; it most likely returns a view or a fixed response.");
            return String.join(" ", sentences);
        }
        List<String> direct = new ArrayList<>();
        List<String> library = new ArrayList<>();
        for (TraceNode child : root.children()) {
            if (child.external()) library.add("`" + name(child) + "`");
            else direct.add("`" + name(child) + "`" + layerHint(child));
        }
        if (!direct.isEmpty()) {
            sentences.add("It calls " + join(direct) + ".");
        }
        for (TraceNode child : root.children()) {
            if (child.external() || child.children().isEmpty()) continue;
            List<String> next = new ArrayList<>();
            for (TraceNode grand : child.children()) {
                next.add("`" + name(grand) + "`" + (grand.external() ? " (from a library)" : layerHint(grand)));
            }
            sentences.add("`" + name(child) + "` in turn calls " + join(next) + ".");
            if (sentences.size() >= 5) break;
        }
        if (!library.isEmpty()) {
            sentences.add("It also uses " + join(library) + ", which " + (library.size() == 1 ? "comes" : "come")
                    + " from a library such as Spring Data rather than from this repository.");
        }
        return String.join(" ", sentences);
    }

    private static String name(TraceNode n) {
        String method = n.method();
        int paren = method.indexOf('(');
        return n.simpleClassName() + "." + (paren > 0 ? method.substring(0, paren) : method) + "()";
    }

    private static String layerHint(TraceNode n) {
        if (n.layer() == null) return "";
        Map<String, String> hints = Map.of("SERVICE", " in the service layer", "REPOSITORY", " to read or save data",
                "ENTITY", " on the data model", "COMPONENT", " in a supporting component");
        return hints.getOrDefault(n.layer(), "");
    }

    private static String join(List<String> items) {
        if (items.size() == 1) return items.get(0);
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }
}
