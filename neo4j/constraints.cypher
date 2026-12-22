CREATE CONSTRAINT draft_fact_identity IF NOT EXISTS
FOR (fact:DraftFact) REQUIRE (fact.companyId, fact.handoverId, fact.factId) IS UNIQUE;

CREATE CONSTRAINT chunk_identity IF NOT EXISTS
FOR (chunk:Chunk) REQUIRE (chunk.companyId, chunk.handoverId, chunk.chunkId) IS UNIQUE;

CREATE INDEX draft_fact_scope IF NOT EXISTS
FOR (fact:DraftFact) ON (fact.companyId, fact.handoverId);

CREATE INDEX chunk_scope IF NOT EXISTS
FOR (chunk:Chunk) ON (chunk.companyId, chunk.handoverId);

CREATE CONSTRAINT approved_graph_revision_identity IF NOT EXISTS
FOR (revision:ApprovedGraphVersion)
REQUIRE (revision.companyId, revision.handoverId, revision.graphRevision) IS UNIQUE;

CREATE CONSTRAINT approved_fact_identity IF NOT EXISTS
FOR (fact:ApprovedFact)
REQUIRE (fact.companyId, fact.handoverId, fact.graphRevision, fact.questionId) IS UNIQUE;

CREATE CONSTRAINT approved_source_identity IF NOT EXISTS
FOR (source:ApprovedSource)
REQUIRE (source.companyId, source.handoverId, source.graphRevision, source.kind, source.sourceId) IS UNIQUE;

CREATE CONSTRAINT draft_graph_update_identity IF NOT EXISTS
FOR (change:DraftGraphUpdate)
REQUIRE (change.companyId, change.handoverId, change.kind, change.targetId) IS UNIQUE;

CREATE CONSTRAINT approved_graph_successor_identity IF NOT EXISTS
FOR (revision:ApprovedGraphVersion)
REQUIRE (revision.companyId, revision.handoverId, revision.baseGraphRevision) IS UNIQUE;

CREATE CONSTRAINT approved_inquiry_reply_identity IF NOT EXISTS
FOR (reply:ApprovedInquiryReply)
REQUIRE (reply.companyId, reply.handoverId, reply.graphRevision, reply.inquiryId) IS UNIQUE;

CREATE CONSTRAINT graph_cleanup_ticket_scope IF NOT EXISTS
FOR (ticket:GraphCleanupTicket) REQUIRE (ticket.companyId, ticket.handoverId) IS UNIQUE;
