package com.reactor.rust.maven;

import java.util.Set;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReactorDoctorMojoTest {
    @Test
    void permitsFullAndNarrowSeparatelyWithTheSameCodegen() {
        assertDoesNotThrow(() -> ReactorDoctorMojo.validateNativeVariants(Set.of(
                artifact("rust-java-rest", null), artifact("java-rust-cache", null),
                artifact("rust-java-rest", "codegen"))));
        assertDoesNotThrow(() -> ReactorDoctorMojo.validateNativeVariants(Set.of(
                artifact("rust-java-rest", "rest-redis"), artifact("java-rust-cache", "rest-redis"),
                artifact("rust-java-rest", "codegen"))));
    }

    @Test
    void rejectsShadowingFullRuntimeOrDubboBesideNarrowCandidate() {
        for (Artifact incompatible : new Artifact[]{artifact("rust-java-rest", null),
                artifact("java-rust-cache", null), artifact("rust-java-rest", "core-runtime"),
                artifact("java-rust-dubbo", null)}) {
            assertThrows(MojoExecutionException.class, () -> ReactorDoctorMojo.validateNativeVariants(Set.of(
                    artifact("rust-java-rest", "rest-redis"), incompatible)));
        }
    }

    private static Artifact artifact(String id, String classifier) {
        return new DefaultArtifact("com.reactor", id, "4.8.2", "compile", "jar", classifier,
                new DefaultArtifactHandler("jar"));
    }
}
