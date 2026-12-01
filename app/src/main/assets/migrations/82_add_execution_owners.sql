ALTER TABLE session_execution_bindings ADD COLUMN ownerKind TEXT NOT NULL DEFAULT 'session';
ALTER TABLE session_execution_bindings ADD COLUMN ownerSessionId TEXT DEFAULT NULL;
CREATE INDEX index_session_execution_bindings_ownerSessionId ON session_execution_bindings(ownerSessionId);

-- Older pipeline IDs have no durable parent relationship; sharing an execution is not proof of ownership.
UPDATE session_execution_bindings SET ownerKind = 'pipeline' WHERE substr(sessionId, 1, 9) = 'pipeline:';
UPDATE session_execution_bindings SET ownerSessionId = sessionId
WHERE ownerKind = 'session' AND EXISTS (SELECT 1 FROM chat_sessions WHERE id = sessionId);
