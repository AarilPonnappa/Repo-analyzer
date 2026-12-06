package com.example.repolens.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.example.repolens.dto.GraphResult;
import com.example.repolens.dto.ParsedCode;
import com.example.repolens.dto.ParsedCode.ClassInfo;

/**
 * GraphService on a small hand-made codebase with a known cycle and a known layer violation:
 *
 *   OrderController -> OrderService (interface) <- OrderServiceImpl -> OrderRepository -> Order
 *   OrderController -> OrderRepository            (violation: skips the service layer)
 *   PaymentClient <-> Billing                     (cycle)
 */
class GraphServiceTest {

    private final GraphService graphService = new GraphService();

    @Test
    void findsTheCycle() {
        GraphResult graph = graphService.build(fixture());
        assertEquals(1, graph.cycles().size());
        assertEquals(List.of("demo.Billing", "demo.PaymentClient"), graph.cycles().get(0));
    }

    @Test
    void findsTheLayerViolation() {
        GraphResult graph = graphService.build(fixture());
        assertEquals(1, graph.violations().size());
        GraphResult.Violation v = graph.violations().get(0);
        assertEquals("demo.OrderController", v.from());
        assertEquals("demo.OrderRepository", v.to());
    }

    @Test
    void mapsInterfaceToItsOnlyImplementationAndGivesItsLayer() {
        GraphResult graph = graphService.build(fixture());
        assertEquals("demo.OrderServiceImpl", graph.interfaceImpls().get("demo.OrderService"));
        assertEquals("SERVICE", graph.layerOf("demo.OrderService"));
    }

    @Test
    void readingOrderPutsDependenciesFirst() {
        GraphResult graph = graphService.build(fixture());
        List<String> order = graph.readingOrder().stream().flatMap(s -> s.classes().stream()).toList();
        assertTrue(order.indexOf("demo.Order") < order.indexOf("demo.OrderRepository"));
        assertTrue(order.indexOf("demo.OrderRepository") < order.indexOf("demo.OrderServiceImpl"));
        assertTrue(order.indexOf("demo.OrderServiceImpl") < order.indexOf("demo.OrderController"));
        // The cycle is read as one step
        assertTrue(graph.readingOrder().stream().anyMatch(s -> s.classes().size() == 2));
    }

    @Test
    void testClassesAreLeftOutOfCyclesAndViolations() {
        GraphResult graph = graphService.build(fixture());
        assertTrue(graph.readingOrder().stream().noneMatch(s -> s.classes().contains("demo.OrderControllerTest")));
    }

    static ParsedCode fixture() {
        return new ParsedCode(List.of(
                cls("Order", "ENTITY", "CLASS", Map.of(), List.of(), false),
                cls("OrderRepository", "REPOSITORY", "INTERFACE", deps("Order", "USES"), List.of(), false),
                cls("OrderService", "OTHER", "INTERFACE", deps("Order", "USES"), List.of(), false),
                cls("OrderServiceImpl", "SERVICE", "CLASS",
                        deps("OrderService", "IMPLEMENTS", "OrderRepository", "INJECTS", "PaymentClient", "INJECTS"),
                        List.of("demo.OrderService"), false),
                cls("OrderController", "CONTROLLER", "CLASS",
                        deps("OrderService", "INJECTS", "OrderRepository", "INJECTS"), List.of(), false),
                cls("PaymentClient", "COMPONENT", "CLASS", deps("Billing", "CALLS"), List.of(), false),
                cls("Billing", "COMPONENT", "CLASS", deps("PaymentClient", "CALLS"), List.of(), false),
                cls("OrderControllerTest", "TEST", "CLASS", deps("OrderController", "USES"), List.of(), true)
        ), List.of(), 8);
    }

    private static Map<String, String> deps(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put("demo." + pairs[i], pairs[i + 1]);
        return map;
    }

    private static ClassInfo cls(String name, String layer, String kind, Map<String, String> deps,
                                 List<String> superTypes, boolean test) {
        return new ClassInfo("demo." + name, name, "demo", kind, layer, "src/main/java/demo/" + name + ".java",
                1, 10, List.of(), superTypes, deps, List.of(), List.of(), test, false);
    }
}
