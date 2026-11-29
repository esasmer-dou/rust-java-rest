package com.reactor.rust.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VerifyNativeAbiMojoTest {

    @TempDir
    Path directory;

    @Test
    void cacheRuntimeVerifiesOnlyItsRedisContract() {
        Properties provenance = provenance(29, 7, 6, 4);

        assertDoesNotThrow(() -> VerifyNativeAbiMojo.verifyProvenance(
                "java-rust-cache", provenance, 29, 7, 6, 6));
    }

    @Test
    void cacheRuntimeRejectsRedisAbiMismatch() {
        Properties provenance = provenance(29, 7, 5, 4);

        assertThrows(
                MojoExecutionException.class,
                () -> VerifyNativeAbiMojo.verifyProvenance(
                        "java-rust-cache", provenance, 29, 7, 6, 6));
    }

    @Test
    void restRuntimeVerifiesEverySharedContract() {
        Properties provenance = provenance(29, 7, 6, 4);

        assertThrows(
                MojoExecutionException.class,
                () -> VerifyNativeAbiMojo.verifyProvenance(
                        "rust-java-rest", provenance, 29, 7, 6, 6));
    }

    @Test
    void selectsSupportedFullClassifiersButNotCodegenOrSources() throws Exception {
        for (String classifier : new String[]{null, "", "core-runtime"}) {
            Artifact runtime = artifact("rust-java-rest", classifier);
            assertEquals(List.of(runtime), VerifyNativeAbiMojo.selectRuntimeArtifacts(Set.of(
                    runtime, artifact("rust-java-rest", "codegen"),
                    artifact("rust-java-rest", "sources"), artifact("java-rust-cache", "javadoc"))));
        }
    }

    @Test
    void selectsBothNarrowRuntimesAlongsideCodegen() throws Exception {
        Artifact rest = artifact("rust-java-rest", "rest-redis");
        Artifact cache = artifact("java-rust-cache", "rest-redis");
        assertEquals(Set.of(rest, cache), Set.copyOf(VerifyNativeAbiMojo.selectRuntimeArtifacts(Set.of(
                rest, cache, artifact("rust-java-rest", "codegen")))));
    }

    @Test
    void ignoresTestScopeForeignAndUnrelatedArtifacts() throws Exception {
        Artifact testRuntime = artifact("rust-java-rest", null);
        testRuntime.setScope("test");
        Artifact foreign = artifact("rust-java-rest", "rest-redis");
        foreign.setGroupId("example");
        assertEquals(List.of(), VerifyNativeAbiMojo.selectRuntimeArtifacts(Set.of(
                testRuntime, foreign, artifact("another-library", null),
                artifact("rust-java-rest", "codegen"))));
    }

    @Test
    void rejectsMixedVariantsAndDubboWithoutRequiringDoctorGoal() {
        for (Artifact incompatible : new Artifact[]{artifact("rust-java-rest", null),
                artifact("java-rust-cache", null), artifact("rust-java-rest", "core-runtime"),
                artifact("java-rust-dubbo", null)}) {
            assertThrows(MojoExecutionException.class, () -> VerifyNativeAbiMojo.selectRuntimeArtifacts(Set.of(
                    artifact("rust-java-rest", "rest-redis"), incompatible)));
        }
    }

    @Test
    void verifiesLegacyAndExplicitFullManifestsFromJars() throws Exception {
        for (String classifier : new String[]{null, "", "core-runtime"}) {
            Properties values = provenance(29, 7, 6, 6);
            verifyJar(jarArtifact("rust-java-rest", classifier, values));
            values.setProperty("artifact.variant", "full");
            verifyJar(jarArtifact("rust-java-rest", classifier, values));
        }
        verifyJar(jarArtifact("java-rust-cache", null, provenance(29, 7, 6, 4)));
    }

    @Test
    void verifiesNarrowManifestsFromBothRuntimeJars() throws Exception {
        for (String id : new String[]{"rust-java-rest", "java-rust-cache"}) {
            Artifact runtime = jarArtifact(id, "rest-redis", narrowProvenance());
            assertEquals(List.of(runtime), VerifyNativeAbiMojo.selectRuntimeArtifacts(Set.of(runtime)));
            verifyJar(runtime);
        }
    }

    @Test
    void rejectsMissingProvenanceInFullAndNarrowJars() throws Exception {
        for (String classifier : new String[]{null, "rest-redis"}) {
            Artifact runtime = jarArtifact("rust-java-rest", classifier, null);
            assertThrows(MojoExecutionException.class, () -> verifyJar(runtime));
        }
    }

    @Test
    void rejectsMissingOrUnreadableRuntimeJar() throws Exception {
        Artifact runtime = artifact("rust-java-rest", "rest-redis");
        assertThrows(MojoExecutionException.class, () -> verifyJar(runtime));
        runtime.setFile(directory.resolve("absent.jar").toFile());
        assertThrows(MojoExecutionException.class, () -> verifyJar(runtime));
        Path broken = Files.createTempFile(directory, "broken-", ".jar");
        Files.writeString(broken, "not a jar");
        runtime.setFile(broken.toFile());
        assertThrows(MojoExecutionException.class, () -> verifyJar(runtime));
    }

    @Test
    void rejectsNarrowClassifierWithFullOrMissingVariant() throws Exception {
        for (String id : new String[]{"rust-java-rest", "java-rust-cache"}) {
            Properties values = provenance(29, 7, 6, 6);
            Artifact missing = jarArtifact(id, "rest-redis", values);
            assertThrows(MojoExecutionException.class, () -> verifyJar(missing));
            values.setProperty("artifact.variant", "full");
            Artifact full = jarArtifact(id, "rest-redis", values);
            assertThrows(MojoExecutionException.class, () -> verifyJar(full));
        }
    }

    @Test
    void rejectsNarrowManifestInFullRuntimeClassifiers() throws Exception {
        for (String id : new String[]{"rust-java-rest", "java-rust-cache"}) {
            for (String classifier : new String[]{null, "", "core-runtime"}) {
                Artifact runtime = jarArtifact(id, classifier, narrowProvenance());
                assertThrows(MojoExecutionException.class, () -> verifyJar(runtime));
            }
        }
    }

    @Test
    void rejectsUnknownManifestVariantAndUnsupportedClassifier() {
        Properties values = provenance(29, 7, 6, 6);
        values.setProperty("artifact.variant", "other");
        assertThrows(MojoExecutionException.class, () -> verify("rust-java-rest", null, values));
        assertThrows(MojoExecutionException.class, () -> verify("java-rust-cache", "rest-redis", values));
        assertThrows(MojoExecutionException.class,
                () -> verify("rust-java-rest", "codegen", provenance(29, 7, 6, 6)));
    }

    @Test
    void rejectsMissingExtraDuplicateAndEmptyNarrowFeatures() {
        for (String id : new String[]{"rust-java-rest", "java-rust-cache"}) {
            for (String features : new String[]{null, "", "dubbo", "redis,dubbo", "redis,redis", "redis,"}) {
                Properties values = narrowProvenance();
                if (features == null) values.remove("features");
                else values.setProperty("features", features);
                assertThrows(MojoExecutionException.class, () -> verify(id, "rest-redis", values));
            }
        }
    }

    @Test
    void rejectsEveryMissingOrWrongNarrowAbiForBothRuntimes() {
        for (String id : new String[]{"rust-java-rest", "java-rust-cache"}) {
            for (String key : new String[]{"rest.abi", "dubbo.abi", "redis.abi", "glowroot.abi"}) {
                Properties missing = narrowProvenance();
                missing.remove(key);
                assertThrows(MojoExecutionException.class, () -> verify(id, "rest-redis", missing));
                Properties wrong = narrowProvenance();
                wrong.setProperty(key, "1");
                assertThrows(MojoExecutionException.class, () -> verify(id, "rest-redis", wrong));
            }
        }
    }

    @Test
    void fullCacheRejectsOmittedSubsystemsWithoutNarrowVariant() {
        for (String key : new String[]{"dubbo.abi", "glowroot.abi"}) {
            Properties values = provenance(29, 7, 6, 6);
            values.setProperty(key, "0");
            assertThrows(MojoExecutionException.class, () -> verify("java-rust-cache", null, values));
        }
    }

    private static Artifact artifact(String id, String classifier) {
        return new DefaultArtifact("com.reactor", id, "4.8.2", "compile", "jar", classifier,
                new DefaultArtifactHandler("jar"));
    }

    private Artifact jarArtifact(String id, String classifier, Properties values) throws IOException {
        Artifact runtime = artifact(id, classifier);
        Path jar = Files.createTempFile(directory, id + "-", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            if (values != null) {
                output.putNextEntry(new JarEntry("native/native-provenance.properties"));
                values.store(output, null);
                output.closeEntry();
            }
        }
        runtime.setFile(jar.toFile());
        return runtime;
    }

    private static void verifyJar(Artifact runtime) throws MojoExecutionException {
        VerifyNativeAbiMojo.verifyArtifact(runtime, 29, 7, 6, 6);
    }

    private static void verify(String id, String classifier, Properties values) throws MojoExecutionException {
        VerifyNativeAbiMojo.verifyProvenance(id, classifier, values, 29, 7, 6, 6);
    }

    private static Properties narrowProvenance() {
        Properties values = provenance(29, 0, 6, 0);
        values.setProperty("artifact.variant", "rest-redis");
        values.setProperty("features", "redis");
        return values;
    }

    private static Properties provenance(int restAbi, int dubboAbi, int redisAbi, int glowrootAbi) {
        Properties values = new Properties();
        values.setProperty("rest.abi", Integer.toString(restAbi));
        values.setProperty("dubbo.abi", Integer.toString(dubboAbi));
        values.setProperty("redis.abi", Integer.toString(redisAbi));
        values.setProperty("glowroot.abi", Integer.toString(glowrootAbi));
        return values;
    }
}
