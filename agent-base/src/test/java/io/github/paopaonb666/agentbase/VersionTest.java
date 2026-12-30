package io.github.paopaonb666.agentbase;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 版本单源：classpath version.properties 过滤结果与失败暴露（禁回退）。 */
class VersionTest {

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void readsFilteredSemanticVersion() throws Exception {
        assertEquals("0.6.0", Version.parse(bytes("version=0.6.0\n")));
        assertEquals("1.2.3-rc1", Version.parse(bytes("version=1.2.3-rc1\n")));
        assertTrue(Version.VERSION.matches("\\d+\\.\\d+\\.\\d+.*"));
    }

    @Test
    void missingEmptyOrUnresolvedPlaceholderFailsLoudly() {
        assertThrows(IllegalStateException.class, () -> Version.parse(bytes("")));
        assertThrows(IllegalStateException.class, () -> Version.parse(bytes("version=\n")));
        assertThrows(IllegalStateException.class,
                () -> Version.parse(bytes("version=${revision}\n")));
        assertThrows(IllegalStateException.class,
                () -> Version.parse(bytes("version=@revision@\n")));
        assertThrows(IllegalStateException.class, () -> Version.parse(bytes("version=abc\n")));
    }
}
