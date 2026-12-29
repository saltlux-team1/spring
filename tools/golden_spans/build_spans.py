"""골든셋 시트를 API-051 업로드 파일로 바꾼다. 정답 구간(evidence_spans)은 DB 조각 기준으로 만든다.

원본 파일 이름으로 자료를 찾고, 근거 조각의 글을 그 자료의 조각에서 찾아 글자 위치를 얻는다.
DB는 읽기만 한다. 표준 라이브러리만 쓴다. 사용법은 README.md를 본다.
"""

import argparse
import csv
import json
import re
import subprocess
import sys
import unicodedata
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path

TRAP = "함정"
# 이보다 짧은 줄("없음", "정상")은 문서 곳곳에 있어 위치를 찾는 데 쓰지 않는다
MIN_KEY_LENGTH = 4
# 한 근거가 떨어진 두 쪽을 이은 것일 때, 뒤쪽 구간으로 인정할 최소 글자 수
MIN_REGION_LENGTH = 10
# 이보다 떨어진 두 줄은 이어진 것으로 보지 않는다
MAX_LINK_LENGTH = 600
# 한 근거의 두 토막 사이가 이 글자 수 이하면 한 구간으로 합친다
MAX_JOIN_GAP = 60
# 조각 끝에서 빠졌다고 볼 공백 수
MAX_STRIPPED = 3
DEFAULT_MIN_COVERAGE = 0.9

# PersonalInfoMasker가 붙이는 표시
MASK_LABEL = re.compile(r"\[(?:주민등록번호|운전면허번호|여권번호|전화번호|이메일|카드번호|계좌번호)\]")
# 근거 원문에서 가려졌을 만한 글자. 그대로 찾지 못한 줄에만 쓴다
MASKABLE = re.compile(r"[\w.%+-]+@[\w-]+(?:\.[\w-]+)+|[A-Z]\d{3}[A-Z0-9]\d{4}|\+?\(?\d[\d()\-‐‑‒–—−. *]{6,}[\d*]")
# 시트의 근거에는 엑셀 수식이 {=D6*E6}처럼 함께 적혀 있다
FORMULA = re.compile(r"\{=[^}]*\}")
FACT_NUMBER = re.compile(r"^F\d+\s*(?:\[(?:필수|부가)\]\s*)?")

CHUNK_SQL = """
SELECT json_build_object('file_name', m.file_name, 'doc_id', c.doc_id, 'start_char', c.start_char,
                         'end_char', c.end_char, 'content', c.content)
  FROM chunks c
  JOIN handover_materials m ON m.handover_id = c.handover_id AND m.id = c.material_id
  JOIN handovers h ON h.company_id = c.company_id AND h.id = c.handover_id
 WHERE {scope}
   AND normalize(m.file_name, NFC) IN ({names})
 ORDER BY c.material_id, c.chunk_no;
"""


class SpanError(Exception):
    """사람이 확인해야 하는 문항"""


@dataclass(frozen=True)
class Document:
    """조각을 다시 이은 자료 하나. text는 글자와 숫자만 남긴 글, starts·ends는 글자마다의 원래 위치"""

    doc_id: str
    text: str
    starts: list[int]
    ends: list[int]


@dataclass(frozen=True)
class Key:
    """근거의 한 줄. start는 이어 붙인 근거에서의 자리"""

    start: int
    text: str

    @property
    def end(self) -> int:
        return self.start + len(self.text)


@dataclass(frozen=True)
class Region:
    """근거의 줄들이 자료에서 차례로 이어진 곳"""

    score: int
    start: int
    end: int
    keys: tuple[Key, ...]


@dataclass
class Result:
    item_id: str
    spans: list[dict] = field(default_factory=list)
    coverage: float | None = None
    problem: str = ""


def normalize(text: str) -> str:
    """띄어쓰기, 표 기호, 전각 글자의 차이를 없앤다. 추출기마다 이 부분이 다르다"""
    return "".join(c for c in unicodedata.normalize("NFKC", text).lower() if c.isalnum())


# ---- DB 조각 → 자료 ----


def to_units(text: str) -> list[str]:
    """Java의 글자 위치는 UTF-16 단위다. 이모지처럼 두 자리를 차지하는 글자는 뒤에 빈 자리를 둔다"""
    units = []
    for char in text:
        units.append(char)
        if ord(char) > 0xFFFF:
            units.append("")

    return units


def find_raw(content: list[str], length: int) -> list[str] | None:
    """조각에서 TextChunker가 앞에 붙인 제목을 뺀 원래 글. 큰 표의 줄처럼 글이 바뀐 조각이면 None"""
    # 조각은 끝 공백을 뺀 글이라 구간보다 짧을 수 있다
    for size in range(length, max(length - MAX_STRIPPED, 1) - 1, -1):
        prefix = len(content) - size
        if prefix == 0 or (prefix > 0 and content[prefix - 1] == "\n"):
            return content[prefix:]

    return None


def to_row_values(content: str) -> str:
    """큰 표의 줄 "매장: 파주, 재고: 4"에서 칸 이름을 뺀다"""
    row = content.rsplit("\n", 1)[-1]

    return " ".join(cell.partition(": ")[2] or cell for cell in row.split(", "))


def build_document(chunks: list[dict]) -> Document:
    doc_ids = {chunk["doc_id"] for chunk in chunks}
    if len(doc_ids) != 1:
        raise SpanError("같은 이름의 자료가 여러 개")
    if any(chunk[key] is None for chunk in chunks for key in ("doc_id", "start_char", "end_char")):
        raise SpanError("조각에 doc_id나 글자 위치가 없음")

    units: dict[int, str] = {}
    rows: dict[int, tuple[int, str]] = {}
    for chunk in chunks:
        start, end = chunk["start_char"], chunk["end_char"]
        raw = find_raw(to_units(chunk["content"]), end - start)
        if raw is None:
            rows[start] = (end, to_row_values(chunk["content"]))
            continue
        for offset, char in enumerate(raw, start):
            if units.setdefault(offset, char) != char:
                raise SpanError("겹친 조각의 글이 서로 달라 글자 위치를 믿을 수 없음")

    return _index(doc_ids.pop(), units, rows)


def _index(doc_id: str, units: dict[int, str], rows: dict[int, tuple[int, str]]) -> Document:
    letters: list[tuple[int, int, str]] = []
    size = max(units, default=-1) + 1
    text = "".join(units.get(i) or " " for i in range(size))
    masked = {i for match in MASK_LABEL.finditer(text) for i in range(*match.span())}
    for offset, char in units.items():
        if char and offset not in masked:
            width = 2 if ord(char) > 0xFFFF else 1
            letters += [(offset, offset + width, letter) for letter in normalize(char)]
    # 줄 안의 자리는 알 수 없으므로 줄 전체를 위치로 쓴다
    for start, (end, values) in rows.items():
        letters += [(start, end, letter) for letter in normalize(MASK_LABEL.sub(" ", values))]
    letters.sort(key=lambda letter: letter[0])

    return Document(
        doc_id=doc_id,
        text="".join(letter for _, _, letter in letters),
        starts=[start for start, _, _ in letters],
        ends=[end for _, end, _ in letters],
    )


# ---- 근거 → 구간 ----


def split_evidence(evidence: str, file_names: list[str]) -> list[tuple[str, str]]:
    """근거 조각을 (파일 이름, 글) 목록으로 나눈다. 머리는 [K1 문서ID | 위치] 또는 [문서ID · 위치]다"""
    stems = {Path(name).stem: name for name in file_names}
    blocks: list[tuple[str, list[str]]] = []
    for line in evidence.splitlines():
        head = re.match(r"\[(?:K\d+\s+)?(\S+)\s*[|·].*\]\s*$", line)
        if head:
            if head[1] not in stems:
                raise SpanError(f"원본 파일에 없는 근거: {head[1]}")
            blocks.append((stems[head[1]], []))
        elif blocks:
            blocks[-1][1].append(line)
        elif line.strip():
            if len(file_names) != 1:
                raise SpanError("근거가 어느 파일에서 나왔는지 알 수 없음")
            blocks.append((file_names[0], [line]))
    if not blocks:
        raise SpanError("근거 조각이 비어 있음")

    return [(name, "\n".join(lines)) for name, lines in blocks]


def to_keys(block: str, document: Document) -> tuple[str, list[Key]]:
    """이어 붙인 근거와 찾을 줄. 줄째로 없으면 표의 칸으로, 그래도 없으면 가려졌을 글자를 빼고 나눈다"""
    evidence = ""
    keys = []
    for line in FORMULA.sub(" ", block).splitlines():
        for part in [line] if normalize(line) in document.text else line.split("|"):
            pieces = [part]
            if normalize(part) not in document.text and MASKABLE.search(part):
                pieces = MASKABLE.split(part)
            for text in map(normalize, pieces):
                if len(text) >= MIN_KEY_LENGTH:
                    keys.append(Key(len(evidence), text))
                evidence += text

    return evidence, keys


def find_occurrences(keys: list[Key], text: str) -> list[tuple[int, Key]]:
    positions = {}
    for key in keys:
        if key.text not in positions:
            positions[key.text] = [match.start() for match in re.finditer(f"(?={re.escape(key.text)})", text)]

    return sorted(((position, key) for key in keys for position in positions[key.text]),
                  key=lambda found: (found[0], found[1].start))


def find_regions(evidence: str, occurrences: list[tuple[int, Key]], text: str) -> list[Region]:
    """근거와 자료에서 줄이 같은 순서로 이어진 곳을 점수가 높은 순서로 준다

    사이에 낀 글이 서로 다르면 그 길이만큼 점수를 뺀다. 쪽마다 되풀이되는 머리글만 맞는
    옆쪽까지 구간이 늘어나는 것을 막는다.
    """
    scores: list[int] = []
    previous: list[int | None] = []
    for index, (position, key) in enumerate(occurrences):
        best, link = 0, None
        for before in range(index - 1, -1, -1):
            before_position, before_key = occurrences[before]
            if position - before_position > MAX_LINK_LENGTH:
                break
            before_end = before_position + len(before_key.text)
            if before_end > position or before_key.end > key.start:
                continue
            found, expected = text[before_end:position], evidence[before_key.end : key.start]
            score = scores[before] - (0 if found == expected else len(found) + len(expected))
            if score > best:
                best, link = score, before
        scores.append(best + len(key.text))
        previous.append(link)

    regions = []
    for index in range(len(occurrences)):
        chain = []
        step: int | None = index
        while step is not None:
            chain.append(occurrences[step])
            step = previous[step]
        end = occurrences[index][0] + len(occurrences[index][1].text)
        regions.append(Region(scores[index], chain[-1][0], end, tuple(key for _, key in reversed(chain))))

    return sorted(regions, key=lambda region: (-region.score, region.start))


def locate(block: str, document: Document) -> tuple[list[tuple[int, int]], int, int]:
    """근거 하나의 구간 목록, 찾은 글자 수, 전체 글자 수. 떨어진 쪽을 이은 근거면 구간이 여럿이다"""
    evidence, keys = to_keys(block, document)
    occurrences = find_occurrences(keys, document.text)
    matched = 0
    found: list[tuple[int, int]] = []
    while regions := find_regions(evidence, occurrences, document.text):
        best = regions[0]
        tied = any(
            region.score == best.score and region.keys == best.keys and region.start != best.start
            for region in regions[1:]
        )
        if found and (tied or best.score < MIN_REGION_LENGTH):
            break
        if tied:
            raise SpanError("같은 글이 문서 여러 곳에 있어 위치를 고를 수 없음")

        found.append((best.start, best.end))
        matched += sum(len(key.text) for key in best.keys)
        # 쓴 줄과 쓴 자리는 다시 쓰지 않는다
        occurrences = [
            (position, key) for position, key in occurrences
            if key not in best.keys and (position + len(key.text) <= best.start or best.end <= position)
        ]

    spans = [(document.starts[start], max(document.ends[start:end])) for start, end in join_near(found)]

    return spans, matched, sum(len(key.text) for key in keys)


def join_near(found: list[tuple[int, int]]) -> list[tuple[int, int]]:
    """추출기가 표와 글의 순서를 바꾸면 한 쪽이 여러 토막으로 잡힌다. 가까운 토막은 한 구간으로 본다"""
    joined: list[tuple[int, int]] = []
    for start, end in sorted(found):
        if joined and start - joined[-1][1] <= MAX_JOIN_GAP:
            joined[-1] = (joined[-1][0], max(joined[-1][1], end))
        else:
            joined.append((start, end))

    return joined


def merge(spans: list[tuple[str, int, int]]) -> list[dict]:
    """겹친 구간을 합친다. 같은 곳을 두 번 세면 Recall의 분모가 커진다"""
    merged: list[list] = []
    for doc_id, start, end in sorted(set(spans)):
        if merged and merged[-1][0] == doc_id and start < merged[-1][2]:
            merged[-1][2] = max(merged[-1][2], end)
        else:
            merged.append([doc_id, start, end])

    return [{"doc_id": doc_id, "start_char": start, "end_char": end} for doc_id, start, end in merged]


def resolve(row: dict, chunks_by_file: dict[str, list[dict]], min_coverage: float) -> Result:
    result = Result(row["골든셋 ID"])
    # 답이 문서에 없는 문항이라 정답 구간도 없다. 빈 목록이면 검색 지표에서 빠진다
    if row["문항 유형"] == TRAP:
        return result

    try:
        spans = []
        coverages = []
        for name, block in split_evidence(row["근거 조각"], to_file_names(row)):
            if name not in chunks_by_file:
                raise SpanError(f"DB에 없는 자료: {name}")
            document = build_document(chunks_by_file[name])
            found, matched, total = locate(block, document)
            coverages.append(matched / total if total else 0.0)
            spans += [(document.doc_id, start, end) for start, end in found]
        result.spans = merge(spans)
        result.coverage = min(coverages)
        if result.coverage < min_coverage:
            result.problem = f"근거 글의 {result.coverage:.0%}만 찾음"
    except SpanError as e:
        result.problem = str(e)

    return result


# ---- 읽기와 쓰기 ----


def to_file_names(row: dict) -> list[str]:
    return [unicodedata.normalize("NFC", name.strip()) for name in row["원본 파일"].splitlines() if name.strip()]


def to_facts(cell: str) -> list[str]:
    return [FACT_NUMBER.sub("", line.strip()) for line in cell.splitlines() if line.strip()]


def to_question(purpose: str, row: dict, spans: list[dict]) -> dict:
    return {
        "purpose": purpose,
        "question": row["질문"].strip(),
        "expectedAnswer": row["정답"].strip(),
        "requiredFacts": to_facts(row["필수 사실"]),
        "optionalFacts": to_facts(row["부가 사실"]),
        "evidence_spans": spans,
    }


def read_golden(path: Path) -> list[dict]:
    with path.open(encoding="utf-8-sig", newline="") as file:
        return [row for row in csv.DictReader(file) if row["골든셋 ID"].strip()]


def group_by_file(lines: list[str]) -> dict[str, list[dict]]:
    grouped = defaultdict(list)
    for line in lines:
        if line.strip():
            chunk = json.loads(line)
            grouped[unicodedata.normalize("NFC", chunk["file_name"])].append(chunk)

    return dict(grouped)


def query_chunks(container: str, handover_id: int | None, file_names: set[str]) -> list[str]:
    # 비밀번호를 받지 않으려고 컨테이너 안의 psql과 그 안의 계정 설정을 쓴다
    sql = CHUNK_SQL.format(
        scope="h.is_evaluation" if handover_id is None else f"h.id = {handover_id}",
        names=", ".join("'" + name.replace("'", "''") + "'" for name in sorted(file_names)),
    )
    psql = 'PGCLIENTENCODING=UTF8 psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -XqAt -v ON_ERROR_STOP=1 -f -'
    done = subprocess.run(
        ["docker", "exec", "-i", container, "sh", "-c", psql], input=sql.encode(), capture_output=True, check=False
    )
    if done.returncode:
        sys.exit(f"DB에서 조각을 읽지 못했어요: {done.stderr.decode(errors='replace').strip()}")

    return done.stdout.decode().split("\n")


def write_review(path: Path, results: list[Result]) -> None:
    with path.open("w", encoding="utf-8-sig", newline="") as file:
        writer = csv.writer(file)
        writer.writerow(["골든셋 ID", "결과", "찾은 비율", "이유", "정답 구간"])
        for result in results:
            coverage = "" if result.coverage is None else f"{result.coverage:.3f}"
            status = "확인 필요" if result.problem else "통과"
            writer.writerow(
                [result.item_id, status, coverage, result.problem, json.dumps(result.spans, ensure_ascii=False)]
            )


def main() -> int:
    parser = argparse.ArgumentParser(description="골든셋 시트 CSV로 API-051 업로드 파일을 만든다")
    parser.add_argument("--dev", type=Path, help="개발용 문항 CSV")
    parser.add_argument("--test", type=Path, help="시험용 문항 CSV")
    parser.add_argument("--out", type=Path, required=True, help="만들 JSON 파일")
    parser.add_argument("--container", default="nagalge-db", help="PostgreSQL 컨테이너 이름")
    parser.add_argument("--handover-id", type=int, help="자료를 올린 건. 없으면 평가 전용 건")
    parser.add_argument("--chunks", type=Path, help="DB 대신 읽을 조각 JSONL")
    parser.add_argument("--min-coverage", type=float, default=DEFAULT_MIN_COVERAGE)
    args = parser.parse_args()
    if not (args.dev or args.test):
        parser.error("--dev나 --test가 필요해요")

    rows = [(purpose, row) for purpose in ("dev", "test") if (path := getattr(args, purpose))
            for row in read_golden(path)]
    file_names = {name for _, row in rows if row["문항 유형"] != TRAP for name in to_file_names(row)}
    if args.chunks:
        lines = args.chunks.read_text(encoding="utf-8").split("\n")
    else:
        lines = query_chunks(args.container, args.handover_id, file_names) if file_names else []
    chunks_by_file = group_by_file(lines)

    results = [resolve(row, chunks_by_file, args.min_coverage) for _, row in rows]
    review = args.out.with_name(args.out.stem + "_review.csv")
    write_review(review, results)
    problems = [result for result in results if result.problem]
    print(f"문항 {len(results)}개 중 {len(results) - len(problems)}개 통과, 확인 필요 {len(problems)}개: {review}")
    if problems:
        print("확인이 필요한 문항이 있어 업로드 파일은 만들지 않았어요.")
        if args.out.exists():
            print(f"{args.out}은 예전에 만든 파일이에요. 올리지 마세요.")
        return 1

    questions = [to_question(purpose, row, result.spans) for (purpose, row), result in zip(rows, results, strict=True)]
    args.out.write_text(json.dumps(questions, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"업로드 파일: {args.out}")

    return 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    sys.exit(main())
