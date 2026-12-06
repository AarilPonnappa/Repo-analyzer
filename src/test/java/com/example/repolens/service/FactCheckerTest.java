package com.example.repolens.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import org.junit.jupiter.api.Test;

class FactCheckerTest {

    private final FactChecker checker = new FactChecker(
            Set.of("OwnerController", "OwnerRepository", "save", "findById"),
            FactChecker.numbersIn("{\"classes\": 25, \"changes\": 23, \"score\": 0.42}"));

    @Test
    void keepsSentencesWithRealNamesAndNumbers() {
        var result = checker.check("`OwnerController` changed 23 times. It calls `OwnerRepository.save()`.");
        assertEquals(0, result.removed().size());
    }

    @Test
    void removesSentencesWithInventedClasses() {
        var result = checker.check("There are 25 classes. `PaymentGateway` talks to Stripe.");
        assertEquals("There are 25 classes.", result.text());
        assertEquals(1, result.removed().size());
    }

    @Test
    void removesNumbersThatArentFacts() {
        assertFalse(checker.passes("`OwnerController` changed 40 times."));
        assertTrue(checker.passes("The hotspot score is 0.42."));
    }

    @Test
    void removesPercentages() {
        assertFalse(checker.passes("About 25% of classes are controllers."));
        assertFalse(checker.passes("About 25 percent of classes are controllers."));
    }

    @Test
    void checksCamelCaseNamesOutsideBackticks() {
        assertFalse(checker.passes("The LegacyBillingService is large."));
        assertTrue(checker.passes("It is a GitHub project built with Spring."));
    }
}
