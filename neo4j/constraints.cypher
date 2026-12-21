CREATE CONSTRAINT draft_fact_identity IF NOT EXISTS
FOR (fact:DraftFact) REQUIRE (fact.companyId, fact.handoverId, fact.factId) IS UNIQUE;

CREATE CONSTRAINT chunk_identity IF NOT EXISTS
FOR (chunk:Chunk) REQUIRE (chunk.companyId, chunk.handoverId, chunk.chunkId) IS UNIQUE;

CREATE INDEX draft_fact_scope IF NOT EXISTS
FOR (fact:DraftFact) ON (fact.companyId, fact.handoverId);

CREATE INDEX chunk_scope IF NOT EXISTS
FOR (chunk:Chunk) ON (chunk.companyId, chunk.handoverId);
