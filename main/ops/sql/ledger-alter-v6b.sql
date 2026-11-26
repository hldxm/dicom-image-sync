
ALTER TABLE sync_artifact
    ADD KEY idx_state (state),
    ALGORITHM=INPLACE,
    LOCK=NONE;
