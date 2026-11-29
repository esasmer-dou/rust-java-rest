package com.reactor.rust.codegen;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ArtifactLayoutVerifierTest {
    private static final String PREFIX = "com/reactor/rust/codegen/";
    private static final String SERVICE = "META-INF/services/javax.annotation.processing.Processor";
    @TempDir Path directory;

    @Test
    void cleanRuntimeAndSeparateCodegenAreAccepted() throws IOException {
        ArtifactLayoutVerifier.main(new String[]{
                jar("runtime.jar", "com/reactor/rust/bridge/NativeBridge.class").toString(),
                codegen().toString(), PREFIX,
                jar("core.jar", "com/dslplatform/json/DslJson.class").toString()});
    }

    @Test
    void foreignServersAndTestDependenciesAreRejectedInBothRuntimeArtifacts() throws IOException {
        Path clean = jar("clean.jar", "com/reactor/rust/bridge/NativeBridge.class");
        Path generator = codegen();
        String[] classes = {
                "org/apache/catalina/startup/Tomcat.class", "org/springframework/context/ApplicationContext.class",
                "org/eclipse/jetty/server/Server.class", "io/undertow/Undertow.class",
                "jakarta/servlet/Servlet.class", "javax/servlet/Servlet.class",
                "reactor/netty/http/server/HttpServer.class", "io/netty/channel/Channel.class",
                "org/junit/jupiter/api/Test.class", "junit/framework/TestCase.class",
                "org/mockito/Mockito.class", "org/testcontainers/containers/GenericContainer.class",
                "com/reactor/rust/example/Application.class",
                "META-INF/versions/21/org/apache/coyote/ProtocolHandler.class"
        };
        for (String entry : classes) {
            Path contaminated = jar("bad.jar", entry);
            for (String[] args : new String[][]{
                    {contaminated.toString(), generator.toString(), PREFIX},
                    {clean.toString(), generator.toString(), PREFIX, contaminated.toString()}}) {
                var failure = assertThrows(IllegalStateException.class, () -> ArtifactLayoutVerifier.main(args));
                assertTrue(failure.getMessage().contains("foreign server or test/sample surface"), entry);
                assertTrue(failure.getMessage().contains("bad.jar"));
            }
        }
    }

    @Test
    void processorIsolationRemainsMandatory() throws IOException {
        Path clean = jar("clean.jar", "com/reactor/rust/bridge/NativeBridge.class");
        Path generator = codegen();
        for (String entry : new String[]{PREFIX + "Processor.class", SERVICE}) {
            Path bad = jar("bad.jar", entry);
            assertThrows(IllegalStateException.class,
                    () -> ArtifactLayoutVerifier.main(new String[]{bad.toString(), generator.toString(), PREFIX}));
        }
        Path missingService = jar("missing.jar", PREFIX + "Processor.class");
        assertThrows(IllegalStateException.class,
                () -> ArtifactLayoutVerifier.main(new String[]{clean.toString(), missingService.toString(), PREFIX}));
    }

    private Path codegen() throws IOException {
        return jar("codegen.jar", PREFIX + "Processor.class", SERVICE);
    }

    private Path jar(String name, String... entries) throws IOException {
        Path path = directory.resolve(name);
        try (var output = new JarOutputStream(Files.newOutputStream(path))) {
            for (String entry : entries) {
                output.putNextEntry(new JarEntry(entry));
                output.write(0);
                output.closeEntry();
            }
        }
        return path;
    }
}
