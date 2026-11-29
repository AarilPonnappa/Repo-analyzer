package com.example.repolens.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.repolens.dto.AnalysisViews.AnswerView;
import com.example.repolens.dto.AnalysisViews.Citation;
import com.example.repolens.model.CodeChunk;
import com.example.repolens.service.SearchService.Hit;
import com.example.repolens.service.SearchService.Index;

/**
 * "Ask the repo": answers a question about the code with citations to exact lines.
 *
 *  1. Hybrid search finds the most relevant code chunks.
 *  2. Gemini answers using only those numbered excerpts, citing them as [1], [2], ...
 *  3. The answer is checked: citations must point to an excerpt that was given, and every class, method
 *     or file name in backticks must exist in the repo. Names that don't are listed as unverified.
 *
 * Without a Gemini key, the best-matching code locations are returned instead of a written answer.
 */
@Service
public class AskService {

    private static final Logger log = LoggerFactory.getLogger(AskService.class);

    private static final int EXCERPTS = 8;
    private static final int SNIPPET_LINES = 40;
    private static final Pattern CITATION = Pattern.compile("\\[(\\d{1,2})\\]");
    private static final Pattern BACKTICKS = Pattern.compile("`([^`\\n]{1,160})`");
    private static final Pattern JAVA_FILE = Pattern.compile("\\b([A-Za-z0-9_]+\\.java)\\b");

    private static final String SYSTEM = """
            You answer questions about one Java codebase, using ONLY the numbered code excerpts you are given.
            Rules:
            - Cite the excerpt for every claim with its number in square brackets, like [2].
            - Write class, method and file names exactly as they appear in the excerpts, wrapped in backticks.
            - If the excerpts don't answer the question, say what they do show and that the rest isn't in them.
            - Never invent classes, methods, files or behavior.
            - Keep the answer under 180 words. Plain sentences or a short list.
            """;

    private final SearchService searchService;
    private final GeminiClient gemini;

    public AskService(SearchService searchService, GeminiClient gemini) {
        this.searchService = searchService;
        this.gemini = gemini;
    }

    public AnswerView ask(long runId, String ownerRepo, String question) {
        String q = question == null ? "" : question.trim();
        if (q.length() > 500) q = q.substring(0, 500);

        List<Hit> hits = searchService.search(runId, q, EXCERPTS);
        if (hits.isEmpty()) {
            return new AnswerView(q, "I couldn't find code related to that question. Try naming a class, "
                    + "an endpoint or a feature, like \"How are owners saved?\"", List.of(), List.of(), "search", false);
        }
        List<Citation> excerpts = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            excerpts.add(citation(i + 1, hits.get(i).chunk()));
        }

        if (!gemini.enabled()) {
            return new AnswerView(q, "AI answers are turned off on this server, so here are the code locations "
                    + "that best match your question.", excerpts, List.of(), "search", true);
        }

        String answer;
        try {
            answer = gemini.generate(SYSTEM, prompt(ownerRepo, q, hits), false);
        } catch (RuntimeException e) {
            log.warn("Ask failed for run {}: {}", runId, e.getMessage());
            return new AnswerView(q, "The AI answer isn't available right now, so here are the code locations "
                    + "that best match your question.", excerpts, List.of(), "search", true);
        }
        return verify(q, answer, excerpts, searchService.index(runId));
    }

    private static String prompt(String ownerRepo, String question, List<Hit> hits) {
        StringBuilder sb = new StringBuilder();
        sb.append("Repository: ").append(ownerRepo).append("\nQuestion: ").append(question).append("\n\nExcerpts:\n");
        for (int i = 0; i < hits.size(); i++) {
            CodeChunk c = hits.get(i).chunk();
            sb.append('[').append(i + 1).append("] ").append(c.getFilePath())
                    .append(" lines ").append(c.getStartLine()).append('-').append(c.getEndLine());
            if (c.getClassName() != null) {
                sb.append(" (").append(c.getClassName());
                if (c.getMethodName() != null) sb.append('.').append(c.getMethodName());
                sb.append(')');
            }
            sb.append("\n```\n").append(c.getContent()).append("\n```\n\n");
        }
        return sb.toString();
    }

    /** Removes citations to excerpts that weren't given, and lists names that don't exist in the repo. */
    AnswerView verify(String question, String answer, List<Citation> excerpts, Index index) {
        // 1. Citations: keep [n] only if n is one of the excerpts
        Set<Integer> used = new TreeSet<>();
        StringBuilder cleaned = new StringBuilder();
        Matcher m = CITATION.matcher(answer);
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            if (n >= 1 && n <= excerpts.size()) {
                used.add(n);
                m.appendReplacement(cleaned, Matcher.quoteReplacement(m.group()));
            } else {
                m.appendReplacement(cleaned, "");
            }
        }
        m.appendTail(cleaned);
        String text = cleaned.toString().replaceAll("[ \\t]+([.,;:])", "$1").trim();

        // 2. Names: every identifier in backticks, and every File.java, must exist in the repo's code
        Set<String> unverified = new LinkedHashSet<>();
        Matcher code = BACKTICKS.matcher(text);
        while (code.find()) {
            if (!spanExists(code.group(1), index)) unverified.add(code.group(1));
        }
        Matcher file = JAVA_FILE.matcher(BACKTICKS.matcher(text).replaceAll(" "));
        while (file.find()) {
            if (!index.codeContains("/" + file.group(1)) && !index.codeContains(file.group(1))) {
                unverified.add(file.group(1));
            }
        }

        // Only the excerpts the answer actually cites (or all of them if it cites none)
        List<Citation> citations = used.isEmpty() ? excerpts
                : excerpts.stream().filter(c -> used.contains(c.n())).toList();
        boolean verified = unverified.isEmpty() && !used.isEmpty();
        return new AnswerView(question, text, citations, new ArrayList<>(unverified), "gemini", verified);
    }

    private static boolean spanExists(String span, Index index) {
        String s = span.trim();
        if (s.startsWith("@")) s = s.substring(1);
        if (s.startsWith("/") || s.contains(" ")) {
            // a URL path or a phrase: check the identifiers inside it
            Matcher id = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{2,}").matcher(s);
            while (id.find()) {
                if (!index.codeContains(id.group())) return false;
            }
            return true;
        }
        for (String part : s.replace("()", "").split("[.#(),<>\\[\\]:]+")) {
            String p = part.trim();
            if (p.length() < 2) continue;
            if (!index.codeContains(p)) return false;
        }
        return true;
    }

    private static Citation citation(int n, CodeChunk c) {
        String[] lines = c.getContent().split("\n", -1);
        String snippet = lines.length <= SNIPPET_LINES ? c.getContent()
                : String.join("\n", java.util.Arrays.copyOf(lines, SNIPPET_LINES)) + "\n// ...";
        return new Citation(n, c.getFilePath(), c.getStartLine(), c.getEndLine(), c.getClassName(),
                c.getMethodName(), snippet);
    }
}
