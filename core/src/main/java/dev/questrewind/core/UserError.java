package dev.questrewind.core;

/** An error whose message is written for the person using the app. */
public class UserError extends RuntimeException {
    public UserError(String message) { super(message); }
}
