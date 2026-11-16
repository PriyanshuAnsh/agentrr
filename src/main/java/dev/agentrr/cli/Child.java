package dev.agentrr.cli;

import dev.agentrr.core.CliException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs the agent as a child process with inherited stdio, finalizing exactly once even on Ctrl-C. */
final class Child {
    private Child() {}

    static int run(List<String> cmd, Path dir, Map<String, String> env, java.util.function.IntConsumer finish) {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).inheritIO();
        pb.environment().putAll(env);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new CliException("cannot start '" + String.join(" ", cmd) + "': " + e.getMessage());
        }
        AtomicBoolean done = new AtomicBoolean();
        Thread hook = new Thread(() -> {
            if (!done.compareAndSet(false, true)) return;
            try {
                if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroy();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            finish.accept(p.isAlive() ? 130 : p.exitValue());
        });
        Runtime.getRuntime().addShutdownHook(hook);
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroy();
            code = 130;
        }
        if (done.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // already shutting down
            }
            finish.accept(code);
        }
        return code;
    }
}
