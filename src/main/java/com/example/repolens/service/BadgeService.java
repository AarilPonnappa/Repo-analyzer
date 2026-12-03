package com.example.repolens.service;

import org.springframework.stereotype.Service;

/**
 * Draws a README badge like  [ RepoLens | B · 0 cycles ]  as SVG, in the style of shields.io.
 */
@Service
public class BadgeService {

    public String badge(String grade, Integer cycles) {
        if (grade == null) {
            return svg("RepoLens", "not analyzed", "#9f9f9f");
        }
        int c = cycles == null ? 0 : cycles;
        String message = grade + " · " + c + (c == 1 ? " cycle" : " cycles");
        return svg("RepoLens", message, color(grade));
    }

    private static String color(String grade) {
        return switch (grade) {
            case "A" -> "#2ea44f";
            case "B" -> "#4c9a2a";
            case "C" -> "#dfb317";
            case "D" -> "#fe7d37";
            default -> "#e05d44";
        };
    }

    private static String svg(String label, String message, String color) {
        int lw = width(label);
        int mw = width(message);
        int total = lw + mw;
        return """
                <svg xmlns="http://www.w3.org/2000/svg" width="%d" height="20" role="img" aria-label="%s: %s">
                  <title>%s: %s</title>
                  <linearGradient id="s" x2="0" y2="100%%"><stop offset="0" stop-color="#bbb" stop-opacity=".1"/><stop offset="1" stop-opacity=".1"/></linearGradient>
                  <clipPath id="r"><rect width="%d" height="20" rx="3" fill="#fff"/></clipPath>
                  <g clip-path="url(#r)">
                    <rect width="%d" height="20" fill="#555"/>
                    <rect x="%d" width="%d" height="20" fill="%s"/>
                    <rect width="%d" height="20" fill="url(#s)"/>
                  </g>
                  <g fill="#fff" text-anchor="middle" font-family="Verdana,Geneva,DejaVu Sans,sans-serif" font-size="11">
                    <text x="%d" y="15" fill="#010101" fill-opacity=".3">%s</text>
                    <text x="%d" y="14">%s</text>
                    <text x="%d" y="15" fill="#010101" fill-opacity=".3">%s</text>
                    <text x="%d" y="14">%s</text>
                  </g>
                </svg>
                """.formatted(total, esc(label), esc(message), esc(label), esc(message), total,
                lw, lw, mw, color, total,
                lw / 2, esc(label), lw / 2, esc(label),
                lw + mw / 2, esc(message), lw + mw / 2, esc(message));
    }

    // Roughly 7 px per character at 11 px Verdana, plus padding
    private static int width(String text) {
        return (int) Math.round(text.length() * 6.8) + 12;
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
