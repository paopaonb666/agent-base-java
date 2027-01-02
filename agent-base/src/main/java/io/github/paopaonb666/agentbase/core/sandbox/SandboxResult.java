package io.github.paopaonb666.agentbase.core.sandbox;

public record SandboxResult(String sandboxId, int exitCode, String stdout, String stderr,
                            boolean timedOut, long durationMs) {
    public boolean ok() {
        return !timedOut && exitCode == 0;
    }
}
