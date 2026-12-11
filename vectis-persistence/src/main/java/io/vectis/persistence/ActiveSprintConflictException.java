package io.vectis.persistence;

import java.util.UUID;

/**
 * Thrown when starting a sprint would leave its board with more than one active sprint. The start
 * looks for the board's active sprint under the workspace lock and names it; the
 * {@code sprint_board_single_active_idx} constraint backs that check, and a violation of it is
 * translated here too, without the active sprint's key.
 */
public class ActiveSprintConflictException extends RuntimeException {

    private final transient String activeKey;

    public ActiveSprintConflictException(UUID boardId, Throwable cause) {
        super("board " + boardId + " already has an active sprint", cause);
        this.activeKey = null;
    }

    /** The board's active sprint is the one with {@code activeKey}. */
    public ActiveSprintConflictException(UUID boardId, String activeKey) {
        super("board " + boardId + " already has an active sprint, " + activeKey);
        this.activeKey = activeKey;
    }

    /** The key of the board's active sprint, or null if only the constraint refused the start. */
    public String activeKey() {
        return activeKey;
    }
}
