package io.vectis.persistence;

import io.vectis.domain.SprintStatus;

/**
 * Thrown when {@link SprintRepository#start} or {@link SprintRepository#complete} targets
 * a row that is no longer in the state the caller's in-memory {@link io.vectis.domain.Sprint}
 * assumed. {@code Sprint.start()}/{@code Sprint.complete()} only validate the caller's own
 * copy, not the database's current row — without this guard a stale or concurrently-modified
 * sprint could be silently pushed through an illegal transition (e.g. re-activating an
 * already-completed sprint), since a blind {@code UPDATE} reports success either way. The state
 * the row is in is read under the same lock, so the refusal can name it.
 */
public class IllegalSprintTransitionException extends RuntimeException {

    private final transient String sprint;
    private final transient SprintStatus actual;

    /**
     * @param sprint    the sprint's key, or its id while it has none
     * @param expected  the state the transition leaves from
     * @param attempted the state it was to reach
     * @param actual    the state the row is in, or null if it is gone
     */
    public IllegalSprintTransitionException(String sprint, SprintStatus expected, SprintStatus attempted,
                                            SprintStatus actual) {
        super("sprint " + sprint + " is " + actual + ", not " + expected + " — refusing transition to " + attempted);
        this.sprint = sprint;
        this.actual = actual;
    }

    /** The sprint's key, or its id while it has none. */
    public String sprint() {
        return sprint;
    }

    /** The state the stored sprint is in, or null if it is gone. */
    public SprintStatus actual() {
        return actual;
    }
}
