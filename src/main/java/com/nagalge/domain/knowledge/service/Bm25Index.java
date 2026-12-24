package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.dto.EvidenceDto.Candidate;
import com.nagalge.domain.knowledge.repository.EvidenceRepository;
import com.nagalge.domain.knowledge.repository.EvidenceRepository.ChunkText;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.*;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * BM25 검색 (Lucene 기본값 k1=1.2, b=0.75).
 * 단어는 소문자로 바꾸고 띄어쓰기와 기호에서만 나눈다. 형태소 분석은 하지 않는다.
 * 건마다 메모리에 색인을 두고, 조각이 추가되거나 지워지면 다시 만든다.
 */
@Component
public class Bm25Index {
    private static final Logger log = LoggerFactory.getLogger(Bm25Index.class);
    private static final Pattern WORD = Pattern.compile("\\w+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String ID = "id";
    private static final String TEXT = "text";
    private static final int MAX_INDEXES = 20;  // 메모리에 두는 건 수. 넘으면 오래 안 쓴 건부터 버린다

    private final EvidenceRepository evidenceRepository;
    private final ReentrantLock building = new ReentrantLock();
    private final Map<Long, Loaded> indexes = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Loaded> eldest) {
            return size() > MAX_INDEXES;
        }
    });

    public Bm25Index(EvidenceRepository evidenceRepository) {
        this.evidenceRepository = evidenceRepository;
    }

    public record Hit(long chunkId, double score) {
    }

    private record Loaded(String version, IndexSearcher searcher) {
    }

    /* 점수 높은 순으로 최대 limit 개. 겹치는 단어가 없는 조각은 나오지 않는다 */
    public List<Hit> search(Long companyId, Long handoverId, String queryText, int limit) {
        try {
            IndexSearcher searcher = searcher(companyId, handoverId);
            List<Hit> hits = new ArrayList<>();
            for (ScoreDoc hit : searcher.search(query(queryText), limit).scoreDocs) {
                hits.add(new Hit(searcher.storedFields().document(hit.doc).getField(ID).numericValue().longValue(), hit.score));
            }
            return hits;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    List<Candidate> searchApproved(List<Candidate> candidates, String queryText, int limit) {
        if (candidates.isEmpty()) return List.of();
        // 승인 근거만 색인에 넣어 검색 순위나 limit에 미승인 자료가 영향을 주지 않게 한다.
        try (var directory = new ByteBuffersDirectory()) {
            try (var writer = new IndexWriter(directory, new IndexWriterConfig())) {
                for (int i = 0; i < candidates.size(); i++) {
                    writer.addDocument(document(i, candidates.get(i).text()));
                }
            }
            try (var reader = DirectoryReader.open(directory)) {
                var searcher = new IndexSearcher(reader);
                var results = new ArrayList<Candidate>();
                for (ScoreDoc hit : searcher.search(query(queryText), limit).scoreDocs) {
                    int index = searcher.storedFields().document(hit.doc).getField(ID).numericValue().intValue();
                    var candidate = candidates.get(index);
                    results.add(new Candidate(candidate.evidence(), candidate.text(), candidate.source(), hit.score,
                            candidate.docId(), candidate.startChar(), candidate.endChar()));
                }
                return results;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Query query(String text) {
        var query = new BooleanQuery.Builder();
        words(text).stream().distinct().limit(IndexSearcher.getMaxClauseCount())
                .forEach(word -> query.add(new TermQuery(new Term(TEXT, word)), BooleanClause.Occur.SHOULD));
        return query.build();
    }

    private static Document document(long id, String text) {
        var document = new Document();
        document.add(new StoredField(ID, id));
        document.add(new TextField(TEXT, new Words(words(text))));
        return document;
    }

    static List<String> words(String text) {
        return WORD.matcher(text.toLowerCase(Locale.ROOT)).results().map(MatchResult::group).toList();
    }

    private IndexSearcher searcher(Long companyId, Long handoverId) throws IOException {
        String version = evidenceRepository.findVersion(companyId, handoverId);
        Loaded loaded = indexes.get(handoverId);
        if (loaded != null && loaded.version().equals(version)) {
            return loaded.searcher();
        }
        // 동시에 온 요청은 먼저 온 요청이 만든 색인을 쓴다
        building.lock();
        try {
            loaded = indexes.get(handoverId);
            if (loaded == null || !loaded.version().equals(version)) {
                loaded = new Loaded(version, build(companyId, handoverId));
                indexes.put(handoverId, loaded);
            }
            return loaded.searcher();
        } finally {
            building.unlock();
        }
    }

    private IndexSearcher build(Long companyId, Long handoverId) throws IOException {
        long start = System.nanoTime();
        ByteBuffersDirectory memory = new ByteBuffersDirectory();
        try (IndexWriter writer = new IndexWriter(memory, new IndexWriterConfig())) {
            for (ChunkText chunk : evidenceRepository.findTexts(companyId, handoverId)) {
                writer.addDocument(document(chunk.getId(), chunk.getContent()));
            }
        }
        DirectoryReader reader = DirectoryReader.open(memory);
        log.info("BM25 색인: 건 {} 조각 {} {}ms", handoverId, reader.numDocs(), (System.nanoTime() - start) / 1_000_000);
        return new IndexSearcher(reader);
    }

    /* 나눈 단어를 Lucene 에 그대로 넘긴다 */
    private static final class Words extends TokenStream {
        private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
        private final List<String> words;
        private int next;

        private Words(List<String> words) {
            this.words = words;
        }

        @Override
        public boolean incrementToken() {
            if (next == words.size()) {
                return false;
            }
            clearAttributes();
            term.append(words.get(next++));
            return true;
        }

        @Override
        public void reset() throws IOException {
            super.reset();
            next = 0;
        }
    }
}
