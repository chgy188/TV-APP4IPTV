"""实时英文字幕翻译服务（OCI A1.Flex / Arm64，en -> zh）。

- 引擎：CTranslate2 + SentencePiece 直接加载 Argos en_zh 模型包（底层即 OPUS-MT）
- 刻意不用 argostranslate 包：它的依赖链会拉入 stanza -> torch（ARM 上数 GB），而字幕单句场景用不到
- 模型随部署脚本解压到 ./models/en_zh，启动时预热加载一次并常驻内存
- 仅监听 127.0.0.1，由 nginx 把 /api/translate 反代过来，不暴露公网端口
"""

from __future__ import annotations

import os
import re
import threading
from functools import lru_cache
from pathlib import Path

import ctranslate2
import sentencepiece as spm
from fastapi import FastAPI
from pydantic import BaseModel, Field

BASE_DIR = Path(__file__).resolve().parent
MODEL_DIR = Path(os.environ.get("TRANSLATE_MODEL_DIR", str(BASE_DIR / "models" / "en_zh")))
COMPUTE_TYPE = os.environ.get("TRANSLATE_COMPUTE_TYPE", "int8_float32")
INTRA_THREADS = int(os.environ.get("TRANSLATE_INTRA_THREADS", "1"))
INTER_THREADS = int(os.environ.get("TRANSLATE_INTER_THREADS", "2"))

MAX_CHARS = 500
CACHE_SIZE = 512
# inter_threads=2 时每个模型副本 1 线程，并发上限设 2 正好吃满 2 OCPU
_gate = threading.Semaphore(INTER_THREADS)

app = FastAPI(title="Subtitle Translate", docs_url=None, redoc_url=None)

_sp: spm.SentencePieceProcessor | None = None
_tr: ctranslate2.Translator | None = None
_model_error = ""
_load_lock = threading.Lock()


def _ensure_model() -> None:
    global _sp, _tr, _model_error
    if _tr is not None and _sp is not None:
        return
    with _load_lock:
        if _tr is not None and _sp is not None:
            return
        try:
            model_sub = MODEL_DIR / "model"
            sp_file = MODEL_DIR / "sentencepiece.model"
            if not (model_sub / "model.bin").exists() or not sp_file.exists():
                raise RuntimeError(f"模型文件缺失，请检查 {MODEL_DIR}（应含 model/ 与 sentencepiece.model）")
            sp = spm.SentencePieceProcessor(model_file=str(sp_file))
            tr = ctranslate2.Translator(
                str(model_sub),
                device="cpu",
                compute_type=COMPUTE_TYPE,
                inter_threads=INTER_THREADS,
                intra_threads=INTRA_THREADS,
            )
            _sp = sp
            _tr = tr
            _model_error = ""
        except Exception as exc:  # noqa: BLE001
            _model_error = f"{type(exc).__name__}: {exc}"
            raise


@app.on_event("startup")
def _warmup() -> None:
    # 启动时把模型加载进内存，避免首句请求撞上加载耗时导致 TV 端超时
    try:
        _ensure_model()
    except Exception:  # noqa: BLE001
        pass  # 错误写入 _model_error，health 接口可见


class TranslateRequest(BaseModel):
    text: str = Field(default="", max_length=MAX_CHARS)
    source: str = Field(default="en")
    target: str = Field(default="zh")
    # 兼容 TV 端使用的 from/to 键名（进 model_extra）
    model_config = {"extra": "allow"}


_SENT_SPLIT = re.compile(r"(?<=[.!?])\s+")


def _split_sentences(text: str) -> list[str]:
    """字幕基本都是短句；只有过长文本才按句末标点再切分，避免多句挤一个窗口超限。"""
    if len(text) <= 80:
        return [text]
    parts = [p.strip() for p in _SENT_SPLIT.split(text) if p.strip()]
    return parts or [text]


@lru_cache(maxsize=CACHE_SIZE)
def _translate_uncached(text: str) -> str:
    with _gate:
        _ensure_model()
        assert _sp is not None and _tr is not None
        pieces = [_sp.encode(s, out_type=str) for s in _split_sentences(text)]
        batches = _tr.translate_batch(
            pieces,
            replace_unknowns=True,
            max_batch_size=32,
            batch_type="tokens",
            beam_size=4,
            num_hypotheses=1,
            length_penalty=0.2,
        )
        out = []
        for item in batches:
            s = _sp.decode_pieces(item.hypotheses[0]).replace("▁", " ").replace("_", " ")
            s = s.strip()
            if s.startswith(">>cmn_Hans<<"):
                s = s[len(">>cmn_Hans<<"):].strip()
            out.append(s)
        return "".join(out)


@app.get("/api/translate/health")
def health():
    return {
        "status": "ok",
        "loaded": _tr is not None,
        "model_dir": str(MODEL_DIR),
        "compute_type": COMPUTE_TYPE,
        "error": _model_error,
    }


@app.post("/api/translate")
def translate(req: TranslateRequest):
    text = (req.text or "").strip()
    extra = req.model_extra or {}
    src = str(extra.get("from") or req.source or "en").lower()
    dst = str(extra.get("to") or req.target or "zh").lower()
    if not text or src != "en" or dst != "zh":
        return {"text": text, "skipped": True}
    text = text[:MAX_CHARS]
    try:
        return {"text": _translate_uncached(text)}
    except Exception as exc:  # noqa: BLE001
        return {"error": f"{type(exc).__name__}: {exc}"}
