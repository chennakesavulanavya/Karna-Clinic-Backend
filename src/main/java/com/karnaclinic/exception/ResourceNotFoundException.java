package com.karnaclinic.exception;

/**
 * Thrown when a requested domain resource (such as a doctor or appointment) does not
 * exist in PostgreSQL. Mapped centrally to HTTP {@code 404 Not Found} by
 * {@code ValidationExceptionHandler} (Phase 3.5.14 / P3513-MED-01).
 */
public class ResourceNotFoundException extends RuntimeException {

    public ResourceNotFoundException(String message) {
        super(message);
    }
}
