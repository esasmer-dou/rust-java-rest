package com.reactor.rust.maven;

import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildGateMojoTest {

    @TempDir
    Path tempDir;

    @Test
    void verifyAotRequiresGeneratedMetadata() throws Exception {
        VerifyAotMojo mojo = new VerifyAotMojo();
        field(mojo, "outputDirectory", tempDir.toFile());
        field(mojo, "project", jarProject(null, "compile"));

        assertThrows(MojoExecutionException.class, mojo::execute);
    }

    @Test
    void verifyAotAcceptsCompleteStrictArtifact() throws Exception {
        write("META-INF/reactor/components.idx");
        write("META-INF/reactor/routes.idx");
        write("META-INF/reactor/openapi.json");
        write("META-INF/services/com.reactor.rust.startup.ApplicationDescriptor");
        VerifyAotMojo mojo = new VerifyAotMojo();
        field(mojo, "outputDirectory", tempDir.toFile());
        field(mojo, "project", jarProject(null, "compile"));
        field(mojo, "requireRoutes", true);
        field(mojo, "requireOpenApi", true);

        assertDoesNotThrow(mojo::execute);
    }

    @Test
    void doctorRejectsAotBuildWithoutCodegenProcessorPath() throws Exception {
        ReactorDoctorMojo mojo = doctor(false);

        assertThrows(MojoExecutionException.class, mojo::execute);
    }

    @Test
    void doctorAcceptsInheritedCodegenProcessorPath() throws Exception {
        ReactorDoctorMojo mojo = doctor(true);

        assertDoesNotThrow(mojo::execute);
    }

    @Test
    void classifiedRuntimesRequireGeneratedMetadata() throws Exception {
        VerifyAotMojo mojo = new VerifyAotMojo();
        field(mojo, "outputDirectory", tempDir.toFile());
        String[] classifiers = {"core-runtime", "rest-redis"};
        for (String classifier : classifiers) {
            MavenProject project = jarProject(classifier, "compile");
            assertDoesNotThrow(doctor(project, true)::execute, classifier);
            field(mojo, "project", project);
            var failure = assertThrows(MojoExecutionException.class, mojo::execute, classifier);
            assertTrue(failure.getMessage().contains("Missing generated AOT metadata"), classifier);
        }

        write("META-INF/reactor/components.idx");
        write("META-INF/services/com.reactor.rust.startup.ApplicationDescriptor");
        for (String classifier : classifiers) {
            field(mojo, "project", jarProject(classifier, "compile"));
            assertDoesNotThrow(mojo::execute, classifier);
        }
    }

    @Test
    void doctorRejectsCodegenOnlyDependency() throws Exception {
        assertNotRestRuntime(jarProject("codegen", "compile"));
    }

    @Test
    void doctorRejectsTestOnlyRuntimeDependency() throws Exception {
        assertNotRestRuntime(jarProject(null, "test"));
    }

    private void assertNotRestRuntime(MavenProject project) throws Exception {
        VerifyAotMojo aot = new VerifyAotMojo();
        field(aot, "outputDirectory", tempDir.toFile());
        field(aot, "project", project);
        var failure = assertThrows(MojoExecutionException.class, doctor(project, true)::execute);
        assertTrue(failure.getMessage().contains("No Rust-Java runtime found"));
        assertDoesNotThrow(aot::execute);
    }

    private ReactorDoctorMojo doctor(boolean withProcessor) throws Exception {
        return doctor(jarProject(null, "compile"), withProcessor);
    }

    private ReactorDoctorMojo doctor(MavenProject project, boolean withProcessor) throws Exception {
        if (withProcessor) project.getBuild().addPlugin(compilerPlugin());

        ReactorDoctorMojo mojo = new ReactorDoctorMojo();
        field(mojo, "project", project);
        field(mojo, "startupMode", "aot");
        return mojo;
    }

    private static MavenProject jarProject(String classifier, String scope) {
        Model model = new Model();
        model.setPackaging("jar");
        model.setBuild(new Build());
        MavenProject project = new MavenProject(model);
        project.setArtifacts(Set.of(new DefaultArtifact(
                "com.reactor",
                "rust-java-rest",
                "4.6.0",
                scope,
                "jar",
                classifier,
                new DefaultArtifactHandler("jar"))));
        return project;
    }

    private static Plugin compilerPlugin() {
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.apache.maven.plugins");
        plugin.setArtifactId("maven-compiler-plugin");
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom paths = child(configuration, "annotationProcessorPaths", null);
        Xpp3Dom path = child(paths, "path", null);
        child(path, "groupId", "com.reactor");
        child(path, "artifactId", "rust-java-rest");
        child(path, "classifier", "codegen");
        plugin.setConfiguration(configuration);
        return plugin;
    }

    private static Xpp3Dom child(Xpp3Dom parent, String name, String value) {
        Xpp3Dom child = new Xpp3Dom(name);
        child.setValue(value);
        parent.addChild(child);
        return child;
    }

    private void write(String relative) throws Exception {
        Path file = tempDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "generated");
    }

    private static void field(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
