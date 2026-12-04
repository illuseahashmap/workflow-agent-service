ALTER TABLE knowledge_retrieval_trace ADD COLUMN relation_audit text NOT NULL DEFAULT '';
ALTER TABLE knowledge_retrieval_trace ADD CONSTRAINT knowledge_retrieval_relation_audit_bounded CHECK (octet_length(relation_audit) <= 2048);
