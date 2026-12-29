"""build_spans.py 테스트. 예시 글은 모두 지어낸 것이다."""

import contextlib
import csv
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import build_spans

TEXT = "회의록 샘플-1\n회의실 예약은 사용 전날까지 받는다\n담당자 연락처 [전화번호] 총무팀에 문의\n주차 신청은 매월 첫 월요일에 받는다"


def chunk(content: str, start: int, end: int, *, name: str = "DOC-1.docx", doc_id: str = "4101") -> dict:
    return {"file_name": name, "doc_id": doc_id, "start_char": start, "end_char": end, "content": content}


def golden(evidence: str, *, kind: str = "단순", files: str = "DOC-1.docx") -> dict:
    return {
        "골든셋 ID": "Q-1", "문항 유형": kind, "질문": "언제까지?", "정답": "전날",
        "필수 사실": "F1 전날까지다", "부가 사실": "F2 [부가] 총무팀이 받는다", "근거 조각": evidence, "원본 파일": files,
    }


def resolve(row: dict, chunks: list[dict]) -> build_spans.Result:
    grouped = build_spans.group_by_file([json.dumps(c) for c in chunks])

    return build_spans.resolve(row, grouped, build_spans.DEFAULT_MIN_COVERAGE)


class ResolveTest(unittest.TestCase):
    def found(self, result: build_spans.Result, text: str = TEXT) -> list[str]:
        self.assertEqual(result.problem, "")

        return [text[span["start_char"] : span["end_char"]] for span in result.spans]

    def test_자료_번호와_글자_위치로_바꾼다(self):
        result = resolve(golden("[K1 DOC-1 | s001]\n회의실  예약은 사용\n전날까지 받는다"), [chunk(TEXT, 0, len(TEXT))])

        self.assertEqual(result.spans[0]["doc_id"], "4101")
        self.assertEqual(self.found(result), ["회의실 예약은 사용 전날까지 받는다"])

    def test_제목이_붙고_겹친_조각도_원래_위치를_찾는다(self):
        cut = TEXT.index("담당자")
        chunks = [chunk(TEXT[: cut + 3], 0, cut + 3), chunk("붙인 제목\n" + TEXT[cut:], cut, len(TEXT))]

        result = resolve(golden("[DOC-1 · p001]\n주차 신청은 매월 첫 월요일에 받는다"), chunks)

        self.assertEqual(self.found(result), ["주차 신청은 매월 첫 월요일에 받는다"])

    def test_가려진_전화번호가_있어도_찾는다(self):
        result = resolve(golden("[K1 DOC-1 | s001]\n담당자 연락처 010-1234-5678 총무팀에 문의"), [chunk(TEXT, 0, len(TEXT))])

        self.assertEqual(self.found(result), ["담당자 연락처 [전화번호] 총무팀에 문의"])

    def test_이모지_뒤의_위치는_자바와_같은_단위로_센다(self):
        text = "😀 안내문\n회의실 예약은 전날까지"

        result = resolve(golden("[K1 DOC-1 | s001]\n회의실 예약은 전날까지"), [chunk(text, 0, len(text) + 1)])

        self.assertEqual(result.spans, [{"doc_id": "4101", "start_char": 7, "end_char": 19}])

    def test_칸_이름이_붙은_큰_표의_줄은_줄_전체가_구간이다(self):
        chunks = [chunk("매장: 파주점, 재고: 1,234, 비고: 정상 운영", 10, 32), chunk("매장: 일산점, 재고: 88, 비고: 정상 운영", 33, 52)]

        result = resolve(golden("[K1 DOC-1 | 표]\n| 매장 | 재고 | 비고 |\n|---|---|---|\n| 일산점 | 88 | 정상 운영 |"), chunks)

        self.assertEqual(result.spans, [{"doc_id": "4101", "start_char": 33, "end_char": 52}])

    def test_떨어진_두_쪽을_이은_근거는_구간이_둘이다(self):
        first, last = "첫 쪽에는 신청 기한과 신청 방법을 함께 적는다", "끝 쪽에는 승인한 사람과 승인한 날짜를 적는다"
        text = first + "\n" + "관계없는 글\n" * 100 + last

        result = resolve(golden(f"[K1 DOC-1 | p001 + p029]\n{first}\n{last}"), [chunk(text, 0, len(text))])

        self.assertEqual(self.found(result, text), [first, last])

    def test_옆쪽에_머리글만_같은_글이_있어도_구간이_늘어나지_않는다(self):
        pages = [f"점검 성적서 {n} / 40\n검증팀 담당자 버전 1\n표본 원표 기대 관찰\n표본 번호 S-{n:03} 결과는 {n * 37}건" for n in range(1, 41)]
        text = "\n".join(pages)

        result = resolve(golden(f"[K1 DOC-1 | p001 + p029]\n{pages[0]}\n{pages[28]}"), [chunk(text, 0, len(text))])

        self.assertEqual(self.found(result, text), [pages[0], pages[28]])

    def test_함정_문항은_정답_구간이_없다(self):
        result = resolve(golden("[없는 근거]", kind="함정"), [])

        self.assertEqual((result.spans, result.problem), ([], ""))

    def test_고를_수_없으면_이유를_남긴다(self):
        whole = chunk(TEXT, 0, len(TEXT))
        twice = "회의실 예약은 전날까지\n회의실 예약은 전날까지"
        evidence = "[K1 DOC-1 | s001]\n회의실 예약은 전날까지"
        cases = {
            "DB에 없는 자료": [],
            "만 찾음": [whole],
            "같은 이름의 자료가 여러 개": [whole, chunk(TEXT, 0, len(TEXT), doc_id="4102")],
            "여러 곳": [chunk(twice, 0, len(twice))],
            "글자 위치가 없음": [{**whole, "start_char": None}],
            "겹친 조각": [whole, chunk("다른 글", 0, 4)],
        }
        for reason, chunks in cases.items():
            with self.subTest(reason):
                self.assertIn(reason, resolve(golden(evidence), chunks).problem)


class MainTest(unittest.TestCase):
    def run_main(self, evidence: str) -> tuple[int, Path]:
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        row = golden(evidence)
        with (folder / "dev.csv").open("w", encoding="utf-8-sig", newline="") as file:
            writer = csv.DictWriter(file, row)
            writer.writeheader()
            writer.writerow(row)
        (folder / "chunks.jsonl").write_text(json.dumps(chunk(TEXT, 0, len(TEXT))), encoding="utf-8")
        arguments = ["build_spans.py", "--dev", str(folder / "dev.csv"), "--chunks", str(folder / "chunks.jsonl"),
                     "--out", str(folder / "golden.json")]
        with mock.patch("sys.argv", arguments), contextlib.redirect_stdout(io.StringIO()):
            return build_spans.main(), folder / "golden.json"

    def test_API_051_형식으로_쓴다(self):
        code, out = self.run_main("[K1 DOC-1 | s001]\n회의실 예약은 사용 전날까지 받는다")

        start = TEXT.index("회의실")
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out.read_text(encoding="utf-8")), [{
            "purpose": "dev", "question": "언제까지?", "expectedAnswer": "전날",
            "requiredFacts": ["전날까지다"], "optionalFacts": ["총무팀이 받는다"],
            "evidence_spans": [{"doc_id": "4101", "start_char": start, "end_char": TEXT.index("\n담당자")}],
        }])

    def test_확인할_문항이_있으면_업로드_파일을_만들지_않는다(self):
        code, out = self.run_main("[K1 DOC-1 | s001]\n문서에 전혀 없는 글입니다")

        self.assertEqual(code, 1)
        self.assertFalse(out.exists())
        self.assertIn("확인 필요", out.with_name("golden_review.csv").read_text(encoding="utf-8-sig"))


if __name__ == "__main__":
    unittest.main()
