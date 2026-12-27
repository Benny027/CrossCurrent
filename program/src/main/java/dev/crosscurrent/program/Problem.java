package dev.crosscurrent.program;

/** Something the person has to fix. The text is all they see. */
final class Problem extends Exception {
    private static final long serialVersionUID = 1;

    Problem(String text) {
        super(text);
    }
}
