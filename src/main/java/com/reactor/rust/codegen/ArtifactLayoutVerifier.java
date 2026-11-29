package com.reactor.rust.codegen;

import java.io.IOException;
import java.nio.file.Path;
import java.util.jar.JarFile;

/** Maven verify-phase guard that keeps build-time code out of the production artifact. */
public final class ArtifactLayoutVerifier {

    private static final String PROCESSOR_SERVICE = "META-INF/services/javax.annotation.processing.Processor";
    private static final String[] FOREIGN_RUNTIME_PREFIXES = {
            "org/springframework/", "org/apache/catalina/", "org/apache/coyote/",
            "org/apache/tomcat/", "org/eclipse/jetty/", "io/undertow/",
            "jakarta/servlet/", "javax/servlet/", "reactor/netty/", "io/netty/",
            "org/junit/", "junit/", "org/testng/", "org/mockito/", "org/testcontainers/",
            "org/assertj/", "com/reactor/rust/example/", "com/reactor/rust/dubbo/sample/"
    };

    private ArtifactLayoutVerifier() {}

    public static void main(String[] args) throws IOException {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "Expected: <runtime-jar> <codegen-jar> <class-prefix> [additional-runtime-jar...]");
        }
        Path runtime = Path.of(args[0]);
        Path codegen = Path.of(args[1]);
        String prefix = args[2];
        verifyRuntimeSurface(runtime);
        if (contains(runtime, prefix)) {
            throw new IllegalStateException("Runtime artifact contains build-time classes: " + prefix);
        }
        if (!contains(codegen, prefix)) {
            throw new IllegalStateException("Codegen artifact is missing build-time classes: " + prefix);
        }
        verifyProcessorService(runtime, codegen);
        for (int index = 3; index < args.length; index++) {
            Path additionalRuntime = Path.of(args[index]);
            verifyRuntimeSurface(additionalRuntime);
            if (contains(additionalRuntime, prefix)) {
                throw new IllegalStateException(
                        "Runtime artifact contains build-time classes: " + additionalRuntime);
            }
            if (containsExact(additionalRuntime, PROCESSOR_SERVICE)) {
                throw new IllegalStateException(
                        "Runtime artifact contains annotation processor metadata: " + additionalRuntime);
            }
        }
    }

    private static void verifyRuntimeSurface(Path jar) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            var entries = file.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith("META-INF/versions/")) {
                    int versionEnd = name.indexOf('/', "META-INF/versions/".length());
                    if (versionEnd >= 0) name = name.substring(versionEnd + 1);
                }
                for (String forbidden : FOREIGN_RUNTIME_PREFIXES) {
                    if (name.startsWith(forbidden)) {
                        throw new IllegalStateException(
                                "REST runtime artifact contains a foreign server or test/sample surface: "
                                        + jar + "!" + name);
                    }
                }
            }
        }
    }

    private static void verifyProcessorService(Path runtime, Path codegen) throws IOException {
        if (containsExact(runtime, PROCESSOR_SERVICE)) {
            throw new IllegalStateException("Runtime artifact contains annotation processor metadata");
        }
        if (!containsExact(codegen, PROCESSOR_SERVICE)) {
            throw new IllegalStateException("Codegen artifact is missing annotation processor metadata");
        }
    }

    private static boolean contains(Path jar, String prefix) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            return file.stream().anyMatch(entry -> entry.getName().startsWith(prefix));
        }
    }

    private static boolean containsExact(Path jar, String name) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            return file.getJarEntry(name) != null;
        }
    }
}
