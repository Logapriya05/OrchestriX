package com.orchestrix.execution.domain;

public class IllegalTransitionException extends IllegalStateException {

    public IllegalTransitionException(String what, Object from, Object to) {
        super("Illegal " + what + " transition " + from + " -> " + to);
    }
}
