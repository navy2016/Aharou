CREATE TABLE IF NOT EXISTS context_summaries (
    summaryId TEXT NOT NULL PRIMARY KEY,
    sessionId TEXT NOT NULL,
    markerId TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS index_context_summaries_sessionId ON context_summaries(sessionId);

-- 旧摘要没有生成时的内容版本，不从当前正文伪造来源快照。
CREATE TABLE IF NOT EXISTS context_summary_sources (
    summaryId TEXT NOT NULL,
    sourceId TEXT NOT NULL,
    position INTEGER NOT NULL,
    fingerprint TEXT NOT NULL,
    PRIMARY KEY(summaryId, sourceId)
);
CREATE INDEX IF NOT EXISTS index_context_summary_sources_sourceId ON context_summary_sources(sourceId);
CREATE UNIQUE INDEX IF NOT EXISTS index_context_summary_sources_summaryId_position ON context_summary_sources(summaryId, position);
