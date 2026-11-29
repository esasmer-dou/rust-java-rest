package com.reactor.rust.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarFile;

/** Checks packaged native provenance without loading JNI or starting an application. */
@Mojo(name = "verify-native-abi", defaultPhase = LifecyclePhase.VERIFY, threadSafe = true,
        requiresDependencyResolution = ResolutionScope.COMPILE)
public final class VerifyNativeAbiMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(property = "reactor.native.restAbi", defaultValue = "29")
    private int expectedRestAbi;

    @Parameter(property = "reactor.native.dubboAbi", defaultValue = "7")
    private int expectedDubboAbi;

    @Parameter(property = "reactor.native.redisAbi", defaultValue = "6")
    private int expectedRedisAbi;

    @Parameter(property = "reactor.native.glowrootAbi", defaultValue = "6")
    private int expectedGlowrootAbi;

    @Override
    public void execute() throws MojoExecutionException {
        if ("pom".equals(project.getPackaging())) return;
        List<Artifact> runtimes = selectRuntimeArtifacts(project.getArtifacts());
        if (runtimes.isEmpty()) return;
        for (Artifact runtime : runtimes) {
            verifyArtifact(runtime, expectedRestAbi, expectedDubboAbi, expectedRedisAbi, expectedGlowrootAbi);
        }
        getLog().info("Native ABI and artifact variant verified for " + runtimes.size() + " runtime artifact(s)");
    }

    static List<Artifact> selectRuntimeArtifacts(Set<Artifact> artifacts) throws MojoExecutionException {
        ReactorDoctorMojo.validateNativeVariants(artifacts);
        return artifacts.stream()
                .filter(artifact -> "com.reactor".equals(artifact.getGroupId()))
                .filter(artifact -> !"test".equals(artifact.getScope()))
                .filter(artifact -> "rust-java-rest".equals(artifact.getArtifactId())
                        || "java-rust-cache".equals(artifact.getArtifactId()))
                .filter(artifact -> isRuntimeClassifier(artifact.getClassifier()))
                .toList();
    }

    private static boolean isRuntimeClassifier(String classifier) {
        return classifier == null || classifier.isEmpty()
                || "core-runtime".equals(classifier) || "rest-redis".equals(classifier);
    }

    static void verifyArtifact(Artifact runtime, int expectedRestAbi, int expectedDubboAbi,
            int expectedRedisAbi, int expectedGlowrootAbi) throws MojoExecutionException {
        if (runtime.getFile() == null || !Files.isRegularFile(runtime.getFile().toPath())) {
            throw new MojoExecutionException("Resolved native artifact has no readable JAR: " + runtime.getFile());
        }

        Properties provenance = new Properties();
        try (JarFile jar = new JarFile(runtime.getFile())) {
            var entry = jar.getJarEntry("native/native-provenance.properties");
            if (entry == null) {
                throw new MojoExecutionException(runtime.getArtifactId() + " JAR has no native provenance manifest");
            }
            try (InputStream input = jar.getInputStream(entry)) {
                provenance.load(input);
            }
        } catch (IOException error) {
            throw new MojoExecutionException("Cannot inspect native provenance", error);
        }

        verifyProvenance(
                runtime.getArtifactId(),
                runtime.getClassifier(),
                provenance,
                expectedRestAbi,
                expectedDubboAbi,
                expectedRedisAbi,
                expectedGlowrootAbi);
    }

    static void verifyProvenance(
            String artifactId,
            Properties provenance,
            int expectedRestAbi,
            int expectedDubboAbi,
            int expectedRedisAbi,
            int expectedGlowrootAbi) throws MojoExecutionException {
        verifyProvenance(artifactId, null, provenance, expectedRestAbi, expectedDubboAbi,
                expectedRedisAbi, expectedGlowrootAbi);
    }

    static void verifyProvenance(
            String artifactId,
            String classifier,
            Properties provenance,
            int expectedRestAbi,
            int expectedDubboAbi,
            int expectedRedisAbi,
            int expectedGlowrootAbi) throws MojoExecutionException {
        if (!isRuntimeClassifier(classifier)) {
            throw new MojoExecutionException("Unsupported native runtime classifier: " + classifier);
        }
        String variant = provenance.getProperty("artifact.variant", "full").trim();
        String expectedVariant = "rest-redis".equals(classifier) ? "rest-redis" : "full";
        if (!expectedVariant.equals(variant)) {
            throw new MojoExecutionException("Native artifact variant mismatch: classifier=" + classifier
                    + ", expected=" + expectedVariant + ", packaged=" + variant);
        }
        if ("rest-redis".equals(variant)) {
            if (!"redis".equals(provenance.getProperty("features"))) {
                throw new MojoExecutionException("REST+Redis artifact must contain exactly features=redis");
            }
            assertAbi(provenance, "rest.abi", expectedRestAbi);
            assertAbi(provenance, "dubbo.abi", 0);
            assertAbi(provenance, "redis.abi", expectedRedisAbi);
            assertAbi(provenance, "glowroot.abi", 0);
            return;
        }
        if ("java-rust-cache".equals(artifactId)) {
            if ("0".equals(provenance.getProperty("dubbo.abi", "").trim())
                    || "0".equals(provenance.getProperty("glowroot.abi", "").trim())) {
                throw new MojoExecutionException("Omitted native subsystem ABIs require artifact.variant=rest-redis");
            }
            assertAbi(provenance, "redis.abi", expectedRedisAbi);
            return;
        }

        assertAbi(provenance, "rest.abi", expectedRestAbi);
        assertAbi(provenance, "dubbo.abi", expectedDubboAbi);
        assertAbi(provenance, "redis.abi", expectedRedisAbi);
        assertAbi(provenance, "glowroot.abi", expectedGlowrootAbi);
    }

    private static void assertAbi(Properties values, String key, int expected) throws MojoExecutionException {
        String actual = values.getProperty(key);
        if (!Integer.toString(expected).equals(actual)) {
            throw new MojoExecutionException(
                    "Native ABI mismatch for " + key + ": expected=" + expected + ", packaged=" + actual);
        }
    }
}
