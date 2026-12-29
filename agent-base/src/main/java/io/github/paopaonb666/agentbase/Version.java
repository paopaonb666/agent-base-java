package io.github.paopaonb666.agentbase;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * 基座版本：唯一来源是构建期过滤的 classpath {@code version.properties}
 * （由根 {@code pom.xml} 的 {@code ${revision}} 填充）。资源缺失、为空、
 * 仍含未展开占位符或不符合语义化版本时直接抛错，禁止硬编码回退。
 */
public final class Version {

    private static final Pattern SEMVER = Pattern.compile("\\d+\\.\\d+\\.\\d+([-.+].+)?");

    public static final String VERSION = load();

    private Version() {}

    static String load() {
        InputStream in = Version.class.getResourceAsStream("/version.properties");
        if (in == null) {
            throw new IllegalStateException(
                    "version.properties missing from classpath (build resource filtering broken)");
        }
        try (in) {
            return parse(in);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read version.properties", e);
        }
    }

    static String parse(InputStream in) throws IOException {
        Properties props = new Properties();
        props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        String version = props.getProperty("version", "").trim();
        if (version.isEmpty()) {
            throw new IllegalStateException("version.properties has empty version");
        }
        if (version.contains("${") || version.contains("@")) {
            throw new IllegalStateException(
                    "version.properties contains unresolved placeholder: " + version);
        }
        if (!SEMVER.matcher(version).matches()) {
            throw new IllegalStateException("invalid semantic version: " + version);
        }
        return version;
    }

    public static void main(String[] args) {
        System.out.println(VERSION);
    }
}
