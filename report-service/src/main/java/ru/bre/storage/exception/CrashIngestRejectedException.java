package ru.bre.storage.exception;

public class CrashIngestRejectedException extends RuntimeException {
    public CrashIngestRejectedException(String message) {
        super(message);
    }
}
