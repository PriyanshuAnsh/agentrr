package dev.agentrr.core;

/** A user-facing error: printed without a stack trace. */
public class CliException extends RuntimeException {
    public final int exitCode;

    public CliException(String message) {
        this(message, 2);
    }

    public CliException(String message, int exitCode) {
        super(message);
        this.exitCode = exitCode;
    }
}
