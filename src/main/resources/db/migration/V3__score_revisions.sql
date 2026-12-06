-- Match revisions span seasons and outlive the event-id deduplication window.
CREATE TABLE leaderboard_score_revisions (
    board_id text NOT NULL,
    player_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    PRIMARY KEY (board_id, player_id)
);
