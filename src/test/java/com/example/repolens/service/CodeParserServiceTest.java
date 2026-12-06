package com.example.repolens.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.example.repolens.dto.ParsedCode;
import com.example.repolens.dto.ParsedCode.ClassInfo;
import com.example.repolens.dto.ParsedCode.EndpointInfo;

/** CodeParserService on a tiny Spring project written to a temp folder. */
class CodeParserServiceTest {

    private static final String CONTROLLER = """
            package demo.web;

            import demo.service.OrderService;
            import org.springframework.web.bind.annotation.*;

            @RestController
            @RequestMapping("/orders")
            public class OrderController {
                private final OrderService orderService;

                public OrderController(OrderService orderService) { this.orderService = orderService; }

                @PostMapping
                public String create(@RequestBody String body) { return orderService.place(body); }

                @GetMapping({"/{id}", "/by-id/{id}"})
                public String get(@PathVariable long id) {
                    if (id < 0 || id > 1000) { return "bad"; }
                    return orderService.find(id);
                }
            }
            """;

    private static final String SERVICE = """
            package demo.service;

            public interface OrderService {
                String place(String body);
                String find(long id);
            }
            """;

    private static final String SERVICE_IMPL = """
            package demo.service;

            import demo.data.OrderRepository;
            import lombok.RequiredArgsConstructor;
            import org.springframework.stereotype.Service;

            @Service
            @RequiredArgsConstructor
            public class OrderServiceImpl implements OrderService {
                private final OrderRepository repository;

                public String place(String body) { return repository.save(body); }
                public String find(long id) { return repository.load(id); }
            }
            """;

    private static final String REPOSITORY = """
            package demo.data;

            import org.springframework.stereotype.Repository;

            @Repository
            public class OrderRepository {
                public String save(String s) { return s; }
                public String load(long id) { return String.valueOf(id); }
            }
            """;

    @Test
    void parsesLayersEndpointsAndDependencies() throws IOException {
        Path root = Files.createTempDirectory("repolens-test-");
        try {
            write(root, "src/main/java/demo/web/OrderController.java", CONTROLLER);
            write(root, "src/main/java/demo/service/OrderService.java", SERVICE);
            write(root, "src/main/java/demo/service/OrderServiceImpl.java", SERVICE_IMPL);
            write(root, "src/main/java/demo/data/OrderRepository.java", REPOSITORY);
            write(root, "src/main/java/demo/Broken.java", "public class {");

            ParsedCode parsed = new CodeParserService().parse(root);
            Map<String, ClassInfo> byName = parsed.classes().stream()
                    .collect(Collectors.toMap(ClassInfo::simpleName, c -> c));

            assertEquals(4, parsed.classes().size());
            assertEquals(1, parsed.parseErrors().size());          // Broken.java is reported, not fatal

            assertEquals("CONTROLLER", byName.get("OrderController").layer());
            assertEquals("SERVICE", byName.get("OrderServiceImpl").layer());
            assertEquals("REPOSITORY", byName.get("OrderRepository").layer());

            // Constructor injection, and Lombok's @RequiredArgsConstructor on a final field
            assertEquals("INJECTS", byName.get("OrderController").dependencies().get("demo.service.OrderService"));
            assertEquals("INJECTS", byName.get("OrderServiceImpl").dependencies().get("demo.data.OrderRepository"));

            // Endpoints: base path joined, both paths of a multi-path mapping listed
            var paths = byName.get("OrderController").endpoints().stream()
                    .map(e -> e.httpMethod() + " " + e.path()).toList();
            assertEquals(3, paths.size());
            assertTrue(paths.contains("POST /orders"));
            assertTrue(paths.contains("GET /orders/{id}"));
            assertTrue(paths.contains("GET /orders/by-id/{id}"));

            // Cyclomatic complexity of get(): 1 + if + || = 3
            var get = byName.get("OrderController").methods().stream().filter(m -> m.name().equals("get")).findFirst().orElseThrow();
            assertEquals(3, get.complexity());

            // The call goes to the interface; the tracer follows it into the implementation
            var graph = new GraphService().build(parsed);
            var traces = new RequestFlowService().traceAll(parsed, graph);
            EndpointInfo create = byName.get("OrderController").endpoints().stream()
                    .filter(e -> e.httpMethod().equals("POST")).findFirst().orElseThrow();
            var trace = traces.get(RequestFlowService.endpointKey("demo.web.OrderController", create.methodSignature()));
            assertEquals("OrderServiceImpl", trace.children().get(0).simpleClassName());
            assertEquals("OrderRepository", trace.children().get(0).children().get(0).simpleClassName());
        } finally {
            CloneRepoService.deleteFolder(root);
        }
    }

    private static void write(Path root, String path, String content) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
