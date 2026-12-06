package com.example.repolens.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.repolens.dto.AnalysisViews.AnswerView;
import com.example.repolens.dto.AnalysisViews.Citation;
import com.example.repolens.model.CodeChunk;

class SearchAndAskTest {

    @Test
    void tokenizeSplitsCamelCaseAndStems() {
        List<String> tokens = SearchService.tokenize("findOwnersByLastName saving");
        assertTrue(tokens.contains("findownersbylastname"));
        assertTrue(tokens.contains("owner"));
        assertTrue(tokens.contains("last"));
        assertEquals(SearchService.stem("save"), SearchService.stem("saving"));
        assertEquals(SearchService.stem("save"), SearchService.stem("saved"));
    }

    @Test
    void keywordSearchFindsTheRightMethod() {
        SearchService.Index index = new SearchService.Index(chunks());
        List<Integer> ranking = index.keywordRanking(SearchService.tokenize("How are owners saved?"));
        assertEquals("processCreationForm", index.chunks().get(ranking.get(0)).getMethodName());
    }

    @Test
    void answerVerificationDropsBadCitationsAndFlagsUnknownNames() {
        SearchService.Index index = new SearchService.Index(chunks());
        List<Citation> excerpts = List.of(
                new Citation(1, "src/OwnerController.java", 10, 20, "OwnerController", "processCreationForm", "..."),
                new Citation(2, "src/VetController.java", 5, 9, "VetController", "showVetList", "..."));
        AskService ask = new AskService(null, null);

        AnswerView answer = ask.verify("q",
                "Owners are saved in `OwnerController.processCreationForm` [1] through `OwnerRepository.save` [1]. "
                        + "Emails go through `MailSender` [7].", excerpts, index);

        assertFalse(answer.answer().contains("[7]"));                 // excerpt 7 was never given
        assertEquals(List.of("MailSender"), answer.unverified());     // not in the code
        assertEquals(1, answer.citations().size());                   // only excerpt 1 is cited
        assertFalse(answer.verified());
    }

    private static List<CodeChunk> chunks() {
        return List.of(
                new CodeChunk(1L, "METHOD", "OwnerController", "processCreationForm", "src/OwnerController.java", 10, 20,
                        "public String processCreationForm(Owner owner) { this.owners.save(owner); return \"redirect\"; }", null),
                new CodeChunk(1L, "METHOD", "VetController", "showVetList", "src/VetController.java", 5, 9,
                        "public String showVetList(Model model) { model.addAttribute(vetRepository.findAll()); }", null),
                new CodeChunk(1L, "CLASS", "OwnerRepository", null, "src/OwnerRepository.java", 1, 8,
                        "public interface OwnerRepository extends JpaRepository<Owner, Integer> { }", null));
    }
}
