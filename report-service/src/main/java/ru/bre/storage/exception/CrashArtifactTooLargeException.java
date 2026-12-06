package ru.bre.storage.exception;

public class CrashArtifactTooLargeException extends RuntimeException {
    public CrashArtifactTooLargeException(String message) {
        super(message);
    }
}
