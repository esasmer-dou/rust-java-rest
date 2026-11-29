package com.reactor.rust.bridge;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NativeProvenanceTest {

    @Test
    void verifiesAllPackagedNativeAbiFields() throws Exception {
        byte[] binary = {1, 2, 3, 4};
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binary));
        ClassLoader loader = manifestLoader("""
                schema=2
                rest.abi=29
                dubbo.abi=7
                redis.abi=6
                glowroot.abi=6
                crate.version=0.1.0
                source.revision=abc123
                windows-x64.sha256=%s
                """.formatted(hash));

        NativeProvenance.Manifest manifest =
                NativeProvenance.verifyPackagedBinary(
                        loader,
                        "windows-x64",
                        binary,
                        NativeBridge.EXPECTED_NATIVE_ABI_VERSION
                );

        assertEquals(7, manifest.dubboAbi());
        assertEquals(6, manifest.redisAbi());
        assertEquals(NativeBridge.EXPECTED_GLOWROOT_NATIVE_ABI_VERSION, manifest.glowrootAbi());
        assertEquals(hash, manifest.sha256());
    }

    @Test
    void parsesRuntimeBuildInformation() {
        NativeProvenance.BuildInfo info = NativeProvenance.parseBuildInfo("""
                schema=2
                crate=rust-spring
                crateVersion=0.1.0
                sourceRevision=abc123-dirty
                target=x86_64-pc-windows-msvc
                profile=release
                features=default
                restAbi=24
                dubboAbi=7
                redisAbi=6
                glowrootAbi=1
                """);

        assertEquals(24, info.restAbi());
        assertEquals(7, info.dubboAbi());
        assertEquals(6, info.redisAbi());
        assertEquals(1, info.glowrootAbi());
        assertEquals("abc123-dirty", info.sourceRevision());
    }

    @Test
    void rejectsMissingAbiFields() {
        assertThrows(
                IllegalStateException.class,
                () -> NativeProvenance.parseBuildInfo("schema=2\ncrate=rust-spring\n")
        );
    }

    @Test
    void rejectsMismatchedGlowrootAbiBeforeStartingTheServer() {
        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> NativeLibraryLoader.validateRuntimeProvenance("""
                        schema=2
                        crate=rust-spring
                        crateVersion=0.1.0
                        sourceRevision=abc123
                        target=x86_64-unknown-linux-gnu
                        profile=release
                        features=default
                        restAbi=29
                        dubboAbi=7
                        redisAbi=6
                        glowrootAbi=1
                        """, NativeBridge.EXPECTED_NATIVE_ABI_VERSION)
        );

        assertEquals(
                "Native Glowroot build provenance ABI mismatch: expected "
                        + NativeBridge.EXPECTED_GLOWROOT_NATIVE_ABI_VERSION
                        + " but binary reported 1",
                error.getMessage()
        );
    }

    @Test
    void acceptsOnlyTheExplicitRestRedisBuildAndManifest() throws Exception {
        byte[] binary = {1, 2, 3, 4};
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binary));
        String properties = """
                schema=2
                artifact.variant=rest-redis
                features=redis
                rest.abi=29
                dubbo.abi=0
                redis.abi=6
                glowroot.abi=0
                crate.version=0.1.0
                source.revision=abc123
                windows-x64.sha256=%s
                """.formatted(hash);
        NativeProvenance.Manifest manifest = NativeProvenance.verifyPackagedBinary(
                manifestLoader(properties), "windows-x64", binary, 29);
        assertEquals("rest-redis", manifest.variant());
        assertEquals(0, manifest.dubboAbi());
        assertEquals(6, NativeLibraryLoader.validateRuntimeProvenance(restRedisBuild(), 29, manifest).redisAbi());
        for (String invalid : new String[]{
                properties.replace("features=redis", "features=redis,outbound"),
                properties.replace("artifact.variant=rest-redis\n", ""),
                properties.replace("artifact.variant=rest-redis", "artifact.variant=custom"),
                properties.replace("glowroot.abi=0", "glowroot.abi=6")}) {
            assertThrows(IllegalStateException.class, () -> NativeProvenance.verifyPackagedBinary(
                    manifestLoader(invalid), "windows-x64", binary, 29));
        }
        for (String invalid : new String[]{
                restRedisBuild().replace("features=redis", "features=redis,outbound"),
                restRedisBuild().replace("features=redis", "features=redis,redis"),
                restRedisBuild().replace("dubboAbi=0", "dubboAbi=7"),
                restRedisBuild().replace("redisAbi=6", "redisAbi=0"),
                restRedisBuild().replace("sourceRevision=abc123", "sourceRevision=other")}) {
            assertThrows(IllegalStateException.class,
                    () -> NativeLibraryLoader.validateRuntimeProvenance(invalid, 29, manifest));
        }
        var full = new NativeProvenance.Manifest("abc123", "0.1.0", 7, 6, 6, hash);
        assertThrows(IllegalStateException.class,
                () -> NativeLibraryLoader.validateRuntimeProvenance(restRedisBuild(), 29, full));
    }

    @Test
    void canonicalizesLegacyFeatureNamesWithoutAcceptingDuplicates() {
        assertEquals("dubbo,ffm-fast,redis", NativeProvenance.canonicalFeatures("redis,ffm_fast,dubbo"));
        assertThrows(IllegalStateException.class, () -> NativeProvenance.canonicalFeatures("redis,redis"));
    }

    private static String restRedisBuild() {
        return """
                schema=2
                crate=rust-spring
                crateVersion=0.1.0
                sourceRevision=abc123
                target=x86_64-unknown-linux-gnu
                profile=release
                features=redis
                restAbi=29
                dubboAbi=0
                redisAbi=6
                glowrootAbi=0
                """;
    }

    private static ClassLoader manifestLoader(String manifest) {
        byte[] bytes = manifest.getBytes(StandardCharsets.ISO_8859_1);
        return new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                return "native/native-provenance.properties".equals(name)
                        ? new ByteArrayInputStream(bytes)
                        : null;
            }
        };
    }
}
