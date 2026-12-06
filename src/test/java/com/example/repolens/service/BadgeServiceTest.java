package com.example.repolens.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BadgeServiceTest {

    @Test
    void drawsGradeAndCycles() {
        String svg = new BadgeService().badge("B", 1);
        assertTrue(svg.startsWith("<svg"));
        assertTrue(svg.contains("B · 1 cycle"));
    }

    @Test
    void showsNotAnalyzed() {
        assertTrue(new BadgeService().badge(null, null).contains("not analyzed"));
    }
}
