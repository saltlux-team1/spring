package com.nagalge.domain.evidence.service;

import com.nagalge.domain.evidence.dto.EvidenceDto.Candidate;
import com.nagalge.domain.evidence.repository.EvidenceRepository;
import com.nagalge.domain.evidence.repository.EvidenceRepository.ChunkText;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.*;
import org.apache.lucene.store.ByteBuffersDirectory;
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
@Slf4j
@Component
public class Bm25Index {
    // 한글도 단어로 인식하도록 유니코드 기준으로 나눈다
    private static final Pattern WORD = Pattern.compile("\\w+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String ID = "id";
    private static final String TEXT = "text";
    private static final int MAX_INDEXES = 20;  // 메모리에 두는 건 수. 넘으면 오래 안 쓴 건부터 버린다

    private final EvidenceRepository evidenceRepository;
    // 색인을 한 번에 하나만 만든다
    private final ReentrantLock building = new ReentrantLock();
    // 건 ID 별 색인. 꺼내 쓸 때마다 순서가 뒤로 가서 가장 오래 안 쓴 건이 맨 앞에 온다
    private final Map<Long, Loaded> indexes = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Loaded> eldest) {
            return size() > MAX_INDEXES;
        }
    });

    public Bm25Index(EvidenceRepository evidenceRepository) {
        this.evidenceRepository = evidenceRepository;
    }

    /** 찾은 조각의 번호와 점수. 본문은 DB 에서 다시 읽는다 */
    public record Hit(
            long chunkId,
            double score
    ) {}

    /* 메모리에 둔 건 하나의 색인. version 이 DB 와 다르면 다시 만든다 */
    private record Loaded(
            String version,
            IndexSearcher searcher
    ) {}

    /** 점수 높은 순으로 최대 limit 개. 겹치는 단어가 없는 조각은 나오지 않는다 */
    public List<Hit> search(Long companyId, Long handoverId, String queryText, int limit) {
        try {
            IndexSearcher searcher = getSearcher(companyId, handoverId);
            StoredFields storedFields = searcher.storedFields();
            List<Hit> hits = new ArrayList<>();

            for (ScoreDoc scoreDoc : searcher.search(query(queryText), limit).scoreDocs) {
                long chunkId = storedFields.document(scoreDoc.doc).getField(ID).numericValue().longValue();
                hits.add(new Hit(chunkId, scoreDoc.score));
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

    /* 색인과 질문을 같은 방법으로 나눠야 서로 맞는다 */
    static List<String> words(String text) {

        return WORD.matcher(text.toLowerCase(Locale.ROOT)).results()
                .map(MatchResult::group)
                .toList();
    }

    /* 메모리에 둔 색인을 쓰고, 없거나 조각이 바뀌었으면 새로 만든다 */
    private IndexSearcher getSearcher(Long companyId, Long handoverId) throws IOException {
        String version = evidenceRepository.findVersion(companyId, handoverId);
        Loaded loaded = indexes.get(handoverId);
        if (loaded != null && loaded.version().equals(version)) return loaded.searcher();

        // 동시에 온 요청은 먼저 온 요청이 만든 색인을 쓴다
        building.lock();
        try {
            // 잠금을 기다리는 동안 다른 요청이 만들었을 수 있어 다시 확인한다
            loaded = indexes.get(handoverId);
            if (loaded == null || !loaded.version().equals(version)) {
                loaded = new Loaded(version, buildSearcher(companyId, handoverId));
                indexes.put(handoverId, loaded);
            }

            return loaded.searcher();
        } finally {
            building.unlock();
        }
    }

    /* 건의 모든 조각을 읽어 메모리에 색인을 만든다. 조각이 많으면 첫 검색이 느릴 수 있다 */
    private IndexSearcher buildSearcher(Long companyId, Long handoverId) throws IOException {
        long startedAt = System.nanoTime();
        ByteBuffersDirectory memory = new ByteBuffersDirectory();

        try (IndexWriter writer = new IndexWriter(memory, new IndexWriterConfig())) {
            for (ChunkText chunk : evidenceRepository.findTexts(companyId, handoverId)) {
                writer.addDocument(document(chunk.getId(), chunk.getContent()));
            }
        }

        DirectoryReader reader = DirectoryReader.open(memory);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        log.info("BM25 색인: 건 {} 조각 {} {}ms", handoverId, reader.numDocs(), elapsedMs);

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
            if (next == words.size()) return false;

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
