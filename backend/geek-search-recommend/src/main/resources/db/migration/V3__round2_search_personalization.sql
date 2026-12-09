CREATE TABLE search_personalization (
    user_id BIGINT PRIMARY KEY,
    preferred_categories JSON NOT NULL,
    revision BIGINT NOT NULL
);

CREATE TABLE search_ranking_session (
    token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT NOT NULL,
    preference_revision BIGINT NOT NULL,
    criteria JSON NOT NULL,
    ordered_ids JSON NOT NULL,
    facets JSON NOT NULL,
    page_size INT NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    KEY idx_search_ranking_user (user_id),
    KEY idx_search_ranking_expiry (expires_at)
);
