package com.eventflow.diagnosis;

/** The model reply did not have the shape the contract asks for. Fails the run, never repaired. */
public class ModelOutputException extends RuntimeException {

    public ModelOutputException(String message) {
        super(message);
    }
}
