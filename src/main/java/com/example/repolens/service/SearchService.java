package com.example.repolens.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.repolens.model.CodeChunk;
import com.example.repolens.repository.CodeChunkRepository;

/**
 * Hybrid code search for "Ask the repo".
 *
 *  - Keyword search: BM25 over words from the code, with camelCase split (findOwnerById -> find, owner, by, id).
 *  - Vector search: cosine similarity between the question's embedding and each chunk's embedding.
 *  - The two rankings are merged with reciprocal rank fusion, so a chunk that ranks well in either one shows up.
 *
 * Vectors are compared in Java. One repo has at most a few thousand chunks, which takes a few milliseconds,
 * so no vector extension is needed in the database. Indexes are kept in memory for the most recent repos.
 */
@Service
public class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    private static final int CACHED_INDEXES = 6;
    private static final int RRF_K = 60;
    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;

    private static final Pattern WORD = Pattern.compile("[A-Za-z][A-Za-z0-9]*");
    private static final Set<String> STOPWORDS = Set.of(
            "the", "a", "an", "and", "or", "of", "to", "in", "is", "are", "be", "it", "for", "on", "with", "as",
            "by", "at", "this", "that", "what", "where", "how", "does", "do", "which", "who", "when", "why",
            "from", "into", "can", "get", "set", "return", "public", "private", "protected", "static", "final",
            "void", "new", "null", "true", "false", "import", "package", "class", "string", "int", "long",
            "java", "org", "com", "springframework", "there", "any", "all", "use", "used", "uses", "code", "repo");

    public record Hit(CodeChunk chunk, double score) {}

    private final CodeChunkRepository chunkRepository;
    private final GeminiClient gemini;
    private final Map<Long, Index> cache = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Index> eldest) {
            return size() > CACHED_INDEXES;
        }
    });

    public SearchService(CodeChunkRepository chunkRepository, GeminiClient gemini) {
        this.chunkRepository = chunkRepository;
        this.gemini = gemini;
    }

    public List<Hit> search(long runId, String query, int limit) {
        Index index = index(runId);
        if (index.chunks.isEmpty()) return List.of();

        List<Integer> keywordRanking = index.keywordRanking(tokenize(query));
        List<Integer> vectorRanking = List.of();
        if (index.hasVectors && gemini.enabled()) {
            try {
                vectorRanking = index.vectorRanking(gemini.embedQuery(query));
            } catch (RuntimeException e) {
                log.warn("Query embedding failed, using keywords only: {}", e.getMessage());
            }
        }

        // Reciprocal rank fusion
        Map<Integer, Double> fused = new HashMap<>();
        for (int r = 0; r < keywordRanking.size(); r++) fused.merge(keywordRanking.get(r), 1.0 / (RRF_K + r + 1), Double::sum);
        for (int r = 0; r < vectorRanking.size(); r++) fused.merge(vectorRanking.get(r), 1.0 / (RRF_K + r + 1), Double::sum);

        return fused.entrySet().stream()
                .sorted(Map.Entry.<Integer, Double>comparingByValue().reversed())
                .limit(limit)
                .map(e -> new Hit(index.chunks.get(e.getKey()), e.getValue()))
                .toList();
    }

    /** The index for one run, loaded from the database once and then kept in memory. */
    public Index index(long runId) {
        Index cached = cache.get(runId);
        if (cached != null) return cached;
        Index built = new Index(chunkRepository.findByAnalysisRunIdOrderByIdAsc(runId));
        if (!built.chunks.isEmpty()) {
            cache.put(runId, built);     // not cached while the analysis is still running
        }
        return built;
    }

    // ---------------------------------------------------------------- tokenizing

    /** Lowercase words, with camelCase split and the whole identifier kept too. */
    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null) return tokens;
        Matcher m = WORD.matcher(text);
        while (m.find()) {
            String word = m.group();
            String lower = word.toLowerCase();
            String[] parts = word.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
            if (parts.length > 1 && lower.length() >= 3 && !STOPWORDS.contains(lower)) {
                tokens.add(lower);
            }
            for (String part : parts) {
                String p = stem(part.toLowerCase());
                if (p.length() >= 2 && !STOPWORDS.contains(p)) tokens.add(p);
            }
        }
        return tokens;
    }

    // Very light stemming so "owners" matches "owner" and "saving" matches "save"
    static String stem(String word) {
        String w = word;
        if (w.length() > 4 && w.endsWith("ies")) w = w.substring(0, w.length() - 3) + "y";
        else if (w.length() > 5 && w.endsWith("ing")) w = w.substring(0, w.length() - 3);
        else if (w.length() > 4 && w.endsWith("ed")) w = w.substring(0, w.length() - 2);
        else if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) w = w.substring(0, w.length() - 1);
        // "save", "saved" and "saving" all become "sav"
        if (w.length() > 3 && w.endsWith("e")) w = w.substring(0, w.length() - 1);
        return w;
    }

    // ---------------------------------------------------------------- index

    public static final class Index {
        final List<CodeChunk> chunks;
        private final List<Map<String, Integer>> termFrequencies = new ArrayList<>();
        private final int[] lengths;
        private final Map<String, Integer> documentFrequency = new HashMap<>();
        private final double averageLength;
        private final float[][] vectors;
        final boolean hasVectors;
        private final String allCode;

        Index(List<CodeChunk> chunks) {
            this.chunks = chunks;
            this.lengths = new int[chunks.size()];
            this.vectors = new float[chunks.size()][];
            boolean anyVector = false;
            long total = 0;
            StringBuilder code = new StringBuilder();
            for (int i = 0; i < chunks.size(); i++) {
                CodeChunk c = chunks.get(i);
                List<String> tokens = tokenize(c.getContent());
                // Names matter most: count them three times
                for (int rep = 0; rep < 3; rep++) {
                    tokens.addAll(tokenize(c.getClassName()));
                    tokens.addAll(tokenize(c.getMethodName()));
                    tokens.addAll(tokenize(fileName(c.getFilePath())));
                }
                Map<String, Integer> tf = new HashMap<>();
                for (String t : tokens) tf.merge(t, 1, Integer::sum);
                termFrequencies.add(tf);
                tf.keySet().forEach(t -> documentFrequency.merge(t, 1, Integer::sum));
                lengths[i] = tokens.size();
                total += tokens.size();
                if (c.getEmbedding() != null) {
                    vectors[i] = GeminiClient.fromBytes(c.getEmbedding());
                    anyVector = true;
                }
                code.append(c.getFilePath()).append('\n').append(c.getContent()).append('\n');
            }
            this.averageLength = chunks.isEmpty() ? 1 : (double) total / chunks.size();
            this.hasVectors = anyVector;
            this.allCode = code.toString();
        }

        /** True if the text appears anywhere in the indexed code or file paths. Used to verify names. */
        public boolean codeContains(String text) {
            return allCode.contains(text);
        }

        public List<CodeChunk> chunks() {
            return chunks;
        }

        List<Integer> keywordRanking(List<String> queryTokens) {
            int n = chunks.size();
            double[] scores = new double[n];
            for (String term : new java.util.LinkedHashSet<>(queryTokens)) {
                Integer df = documentFrequency.get(term);
                if (df == null) continue;
                double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
                for (int i = 0; i < n; i++) {
                    Integer f = termFrequencies.get(i).get(term);
                    if (f == null) continue;
                    double norm = f * (BM25_K1 + 1) / (f + BM25_K1 * (1 - BM25_B + BM25_B * lengths[i] / averageLength));
                    scores[i] += idf * norm;
                }
            }
            return rank(scores, 50);
        }

        List<Integer> vectorRanking(float[] query) {
            double[] scores = new double[chunks.size()];
            for (int i = 0; i < chunks.size(); i++) {
                float[] v = vectors[i];
                if (v == null || v.length != query.length) {
                    scores[i] = 0;
                    continue;
                }
                double dot = 0;
                for (int d = 0; d < v.length; d++) dot += v[d] * query[d];
                scores[i] = dot;
            }
            return rank(scores, 50);
        }

        private static List<Integer> rank(double[] scores, int limit) {
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < scores.length; i++) if (scores[i] > 0) ids.add(i);
            ids.sort(Comparator.comparingDouble((Integer i) -> scores[i]).reversed());
            return ids.size() > limit ? ids.subList(0, limit) : ids;
        }

        private static String fileName(String path) {
            return path == null ? null : path.substring(path.lastIndexOf('/') + 1);
        }
    }
}
