package io.github.paopaonb666.agentbase;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 发布版本一致性集成测试（failsafe）：pom {@code ${revision}} 过滤出的
 * JAR manifest {@code Implementation-Version} 与 {@code java -cp jar Version}
 * 输出一致，且无未展开占位符。
 */
class VersionInfoIT {

    @Test
    void jarManifestAndCliVersionMatchExpectedPomRevision() throws Exception {
        String expected = Version.VERSION;
        assertTrue(!expected.contains("${"), "pom revision unresolved: " + expected);
        assertTrue(expected.matches("\\d+\\.\\d+\\.\\d+"), "invalid version: " + expected);
        Path jar = Path.of("target", "agent-base-" + expected + ".jar");
        assertTrue(jar.toFile().isFile(), "jar not built: " + jar);

        try (JarFile jf = new JarFile(jar.toFile())) {
            Manifest manifest = jf.getManifest();
            assertNotNull(manifest, "jar manifest missing");
            String implementationVersion = manifest.getMainAttributes()
                    .getValue(Attributes.Name.IMPLEMENTATION_VERSION);
            assertEquals(expected, implementationVersion);
            var entry = jf.getJarEntry("version.properties");
            assertNotNull(entry, "version.properties missing in jar");
            try (InputStream in = jf.getInputStream(entry)) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(text.contains("version=" + expected), text);
                assertTrue(!text.contains("${"), "unresolved placeholder in jar resource: " + text);
            }
        }

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "-cp", jar.toString(),
                "io.github.paopaonb666.agentbase.Version")
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int exit = process.waitFor();
        assertEquals(0, exit, output);
        assertEquals(expected, output);
    }
}
