package com.orchestrix.events;

/** An event this consumer can never process, so it goes to the dead-letter topic without retries. */
class InvalidEventException extends RuntimeException {

    InvalidEventException(String message) {
        super(message);
    }
}
