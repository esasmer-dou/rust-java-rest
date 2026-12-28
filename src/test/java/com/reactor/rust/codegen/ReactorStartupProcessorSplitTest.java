package com.reactor.rust.codegen;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.processing.Processor;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Golden bytes captured by compiling the pre-split processor, without loading native code. */
class ReactorStartupProcessorSplitTest {
    @TempDir Path directory;

    private static final Map<String, String> FIXTURES = Map.ofEntries(
            Map.entry("generated/split/Fixture.java", """
                    package generated.split;

                    import com.reactor.rust.annotations.*;
                    import com.reactor.rust.di.annotation.*;
                    import com.reactor.rust.exception.ExceptionHandler;

                    @ReactorApplication(name = "Split fixture", version = "3.2.1", description = "APT byte contract")
                    @Component
                    @RequiresProperty(name = "fixture.enabled", value = "true", matchIfMissing = true)
                    @Profile({"prod", "test"})
                    @RequestMapping("/items")
                    public class Fixture {
                        @RustProperty(value = "fixture.label", defaultValue = "hello")
                        String label;
                        private final Repository repository;
                        public Fixture(Repository repository) { this.repository = repository; }

                        @GetMapping("/{id}")
                        public String get(@PathVariable("id") long id,
                                          @RequestParam(value = "limit", defaultValue = "8") int limit,
                                          @HeaderParam("X-Trace") String trace) { return repository.value(); }

                        @PostMapping("/")
                        public Payload post(@RequestBody Payload body) { return body; }

                        @ExceptionHandler(IllegalArgumentException.class)
                        public String bad(IllegalArgumentException error) { return error.getMessage(); }

                        @PostConstruct public void start() {}
                        @PreDestroy public void stop() {}

                        @RequestMapping("/worker")
                        public static class Worker {
                            @GetMapping("/") public String status() { return "ready"; }
                        }
                    }

                    @Component
                    class Repository {
                        String value() { return "value"; }
                    }

                    @Configuration
                    class Wiring {
                        @Bean public Fixture.Worker worker() { return new Fixture.Worker(); }
                    }

                    @ConfigurationProperties("fixture")
                    record Settings(@ConfigDefault("8") int maxRows,
                                    @ConfigDefault("false") boolean strict,
                                    @ConfigDefault("a,b") java.util.List<String> labels) {}
                    """),
            Map.entry("generated/split/Payload.java", """
                    package generated.split;

                    import com.reactor.rust.annotations.*;

                    @Request
                    @Response
                    public record Payload(@NotBlank @Size(min = 1, max = 32) String name,
                                          @Min(1) @Max(100) int count,
                                          @Field(defaultValue = "ready", pattern = "[a-z]+") String state) {}
                    """),
            Map.entry("generated/split/Catalog.java", """
                    package generated.split;

                    import com.reactor.rust.http.client.*;
                    import com.reactor.rust.annotations.*;

                    @ReactorHttpClient(baseUrlProperty = "catalog.url")
                    @HttpCircuitBreaker(windowSize = 8, minimumCalls = 4)
                    public interface Catalog {
                        @HttpExchange(method = HttpMethod.GET, path = "/items/{id}")
                        java.util.concurrent.CompletionStage<String> get(@PathVariable("id") long id, @RequestParam("q") String query);
                    }
                    """));

    @Test
    void preservesGeneratedSourcesAndContractsForSwitchLegacyAndAuto() throws Exception {
        assertEquals(SWITCH_GOLDEN, compile("switch"));
        assertEquals(LEGACY_GOLDEN, compile("legacy"));
        assertEquals(SWITCH_GOLDEN, compile("auto"));
    }

    @Test
    void keepsOrchestratorSmallAndImplementationHelpersPackagePrivate() throws Exception {
        try (var lines = Files.lines(Path.of(
                "src/main/java/com/reactor/rust/codegen/ReactorStartupProcessor.java"))) {
            assertTrue(lines.count() < 500, "Round orchestrator must remain below 500 lines");
        }
        for (Class<?> helper : List.of(ComponentGraphScanner.class, RouteModelCollector.class,
                SwitchDispatchEmitter.class, ValidationCodeEmitter.class,
                HttpClientStubEmitter.class, PropertyMetadataEmitter.class)) {
            assertFalse(Modifier.isPublic(helper.getModifiers()), helper.getName());
            assertFalse(Processor.class.isAssignableFrom(helper), helper.getName());
        }
    }

    private Map<String, String> compile(String mode) throws Exception {
        Path root = Files.createDirectories(directory.resolve(mode));
        Path sources = Files.createDirectories(root.resolve("input"));
        Path generated = Files.createDirectories(root.resolve("generated"));
        Path classes = Files.createDirectories(root.resolve("classes"));
        List<Path> inputs = new ArrayList<>();
        for (var fixture : new TreeMap<>(FIXTURES).entrySet()) {
            Path source = sources.resolve(fixture.getKey());
            Files.createDirectories(source.getParent());
            Files.writeString(source, fixture.getValue(), StandardCharsets.UTF_8);
            inputs.add(source);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, files, diagnostics, List.of(
                    "--release", "21", "-proc:full",
                    "-classpath", System.getProperty("java.class.path"),
                    "-sourcepath", Path.of("platform/starter-http-client/src/main/java")
                            + java.io.File.pathSeparator + sources,
                    "-Areactor.codegen.dispatch=" + mode,
                    "-d", classes.toString(), "-s", generated.toString()),
                    null, files.getJavaFileObjectsFromPaths(inputs));
            task.setProcessors(List.of(new ReactorStartupProcessor(), new ContractManifestProcessor()));
            assertTrue(task.call(), () -> mode + ": " + diagnostics.getDiagnostics());
        }
        Map<String, String> actual = new TreeMap<>();
        digestTree(actual, "source/", generated);
        digestTree(actual, "resource/META-INF/", classes.resolve("META-INF"));
        assertTrue(actual.containsKey("resource/META-INF/reactor/contracts.tsv"));
        assertTrue(actual.containsKey("source/generated/split/Catalog__ReactorHttpClient.java"));
        assertTrue(actual.containsKey("source/generated/split/Payload__ReactorValidator.java"));
        return actual;
    }

    private void digestTree(Map<String, String> output, String prefix, Path root) throws Exception {
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
                output.put(prefix + relative, HexFormat.of().formatHex(digest));
            }
        }
    }

    private static final Map<String, String> SWITCH_GOLDEN = Map.ofEntries(
            Map.entry("resource/META-INF/reactor/components.idx",
                    "84eadf1eaa61b94e7874227788ef20a3b30aeb8a30f0eb61f208b46b45702ad2"),
            Map.entry("resource/META-INF/reactor/configuration-metadata.json",
                    "0e931486e267a6978bfec0aeaa776dfdc2e18e59ba4997109cf7d01e214b388e"),
            Map.entry("resource/META-INF/reactor/contracts.tsv",
                    "71901355e4ccd630aba7b6d23930fc0599b07003996bfc2f2bab1cbf2244d6ea"),
            Map.entry("resource/META-INF/reactor/openapi.json",
                    "98578e5b543d97af7ff4a1ef4b696475e0e4c468961d3466cae9cd89b3b64963"),
            Map.entry("resource/META-INF/reactor/properties.idx",
                    "669ad6b689390c497aebd550bee11daebbf53711ed0f354a416683c85bd8a584"),
            Map.entry("resource/META-INF/reactor/routes.idx",
                    "0fb4abe7da85aedacdac88f2479066dc292d69d82ea3c819ddba17f090046751"),
            Map.entry("resource/META-INF/services/com.reactor.rust.startup.ApplicationDescriptor",
                    "6ce3b34ceb68983c8594172afb53f2c7306699c731f18ba14d5f4f74c88722cb"),
            Map.entry("source/com/reactor/generated/ReactorApplicationDescriptor__Dispatch.java",
                    "41effc40793f422a7a42e8db61e2a2ce6aaac60d4493058d33cf6ab89672ee11"),
            Map.entry("source/com/reactor/generated/ReactorApplicationDescriptor.java",
                    "0ff184befe783fef39caf0204fff1a60a4139650da8400f876792322bc5d3230"),
            Map.entry("source/generated/split/Catalog__ReactorHttpClient.java",
                    "ca48499e6f833738521324631aea87f2ba68d3b9fb9fed710e8b7123b2b27f97"),
            Map.entry("source/generated/split/Fixture__ReactorFactory.java",
                    "d3f86293d1aeabd15470ec69efa2befec050f98c0498ba9b7b6789c43606dfb6"),
            Map.entry("source/generated/split/Payload__ReactorValidator.java",
                    "06267991ba895c17a62b158de561e8095f5e2f4b01ad8b0b9e9963c192defecf"),
            Map.entry("source/generated/split/Repository__ReactorFactory.java",
                    "6e1ecce855bb3cd22f079efa552dfa5b833c8ffa8fa6890fd799128d21585392"),
            Map.entry("source/generated/split/Settings__ReactorFactory.java",
                    "afd5529bbd141cb0474e1bdf98aae30e2837ac6029d117c1e7b1a84bfa295f0a"),
            Map.entry("source/generated/split/Wiring__ReactorFactory.java",
                    "aba2f668265766c962ca5aace82a13d6745158d97b1a308115d075fd8b63c73d"));

    private static final Map<String, String> LEGACY_GOLDEN = Map.ofEntries(
            Map.entry("resource/META-INF/reactor/components.idx",
                    "84eadf1eaa61b94e7874227788ef20a3b30aeb8a30f0eb61f208b46b45702ad2"),
            Map.entry("resource/META-INF/reactor/configuration-metadata.json",
                    "0e931486e267a6978bfec0aeaa776dfdc2e18e59ba4997109cf7d01e214b388e"),
            Map.entry("resource/META-INF/reactor/contracts.tsv",
                    "71901355e4ccd630aba7b6d23930fc0599b07003996bfc2f2bab1cbf2244d6ea"),
            Map.entry("resource/META-INF/reactor/openapi.json",
                    "98578e5b543d97af7ff4a1ef4b696475e0e4c468961d3466cae9cd89b3b64963"),
            Map.entry("resource/META-INF/reactor/properties.idx",
                    "669ad6b689390c497aebd550bee11daebbf53711ed0f354a416683c85bd8a584"),
            Map.entry("resource/META-INF/reactor/routes.idx",
                    "0fb4abe7da85aedacdac88f2479066dc292d69d82ea3c819ddba17f090046751"),
            Map.entry("resource/META-INF/services/com.reactor.rust.startup.ApplicationDescriptor",
                    "6ce3b34ceb68983c8594172afb53f2c7306699c731f18ba14d5f4f74c88722cb"),
            Map.entry("source/com/reactor/generated/ReactorApplicationDescriptor.java",
                    "0ff184befe783fef39caf0204fff1a60a4139650da8400f876792322bc5d3230"),
            Map.entry("source/generated/split/Catalog__ReactorHttpClient.java",
                    "ca48499e6f833738521324631aea87f2ba68d3b9fb9fed710e8b7123b2b27f97"),
            Map.entry("source/generated/split/Fixture__ReactorFactory.java",
                    "0f9dc466b6f9e88784723a8ec1f2d2b28c8e983cc8a91db24465e4bf23e88c7d"),
            Map.entry("source/generated/split/Payload__ReactorValidator.java",
                    "06267991ba895c17a62b158de561e8095f5e2f4b01ad8b0b9e9963c192defecf"),
            Map.entry("source/generated/split/Repository__ReactorFactory.java",
                    "6e1ecce855bb3cd22f079efa552dfa5b833c8ffa8fa6890fd799128d21585392"),
            Map.entry("source/generated/split/Settings__ReactorFactory.java",
                    "afd5529bbd141cb0474e1bdf98aae30e2837ac6029d117c1e7b1a84bfa295f0a"),
            Map.entry("source/generated/split/Wiring__ReactorFactory.java",
                    "ec0f054f6b00948b8ea4c94b76725b13377e41402147e5372a1bb12e53df420c"));
}
