# 골든셋 정답 구간 만들기

골든셋 시트를 API-051 업로드 파일(JSON)로 바꾼다.
시트에는 문서 ID와 근거 글만 있고, 검색 지표는 DB의 `chunks.doc_id`(자료 번호)와 글자 위치로 계산한다.
그래서 `원본 파일` 이름으로 자료를 찾고, `근거 조각`의 글을 그 자료의 조각에서 찾아 `evidence_spans`를 만든다.

Python 3.12 이상이면 되고 설치할 것은 없다. DB는 읽기만 한다.

## 순서

1. 평가 전용 건(`handovers.is_evaluation`)에 원본 문서를 올리고 자료 처리가 끝나기를 기다린다.
2. 시트의 `골든셋` 탭을 CSV로 내려받는다.
3. 실행한다.

```bash
python tools/golden_spans/build_spans.py --dev dev.csv --test test.csv --out golden.json
```

| 옵션 | 뜻 |
|---|---|
| `--dev`, `--test` | 개발용, 시험용 문항 CSV. 하나만 줘도 된다. API-051은 개발용 100, 시험용 300문항이 모두 있어야 받는다 |
| `--handover-id` | 평가 전용 건이 아닌 다른 건의 자료를 쓸 때 |
| `--container` | PostgreSQL 컨테이너 이름. 기본값 `nagalge-db` |
| `--chunks` | DB 대신 읽을 JSONL. 한 줄에 `file_name`, `doc_id`, `start_char`, `end_char`, `content` |
| `--min-coverage` | 근거 글을 이 비율보다 적게 찾으면 확인 대상으로 둔다. 기본값 0.9 |

## 결과

- `golden_review.csv`: 문항마다 통과 여부, 찾은 비율, 이유, 정답 구간
- `golden.json`: 업로드 파일. **모든 문항이 통과했을 때만** 만든다

확인이 필요한 문항은 시트의 `근거 조각`이나 `원본 파일`을 고친 뒤 다시 실행한다.
함정 문항은 답이 문서에 없으므로 정답 구간이 빈 목록이고, 검색 지표에서 빠진다.

## 다시 실행해야 할 때

- 문서를 새로 올렸을 때: 자료 번호가 바뀐다
- 글자 추출, 개인정보 가리기, 조각 나누기 코드를 고친 뒤 자료를 다시 처리했을 때: 글자 위치가 바뀐다

골든셋과 결과 파일에는 회사 문서 내용이 있으므로 커밋하지 않는다.

## 테스트

```bash
python -m unittest discover -s tools/golden_spans
```
