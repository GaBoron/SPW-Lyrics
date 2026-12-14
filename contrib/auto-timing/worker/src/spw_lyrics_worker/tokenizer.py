"""Multilingual lyric tokenizer and romanizer for MMS-FA / SOFA forced alignment."""

from __future__ import annotations

import re
from dataclasses import dataclass

import pykakasi
from pypinyin import Style, lazy_pinyin

_SMALL_OR_COMBINE_KANA = set("ゃゅょぁぃぅぇぉっゎャュョァィゥェォッヮーヶヵ")
_ATTACH_PUNCTUATION = set(
    ",.?!;:)]}\"'…—-~，。？！；：、）」』》】”’～·"
)
_PAUSE_PUNCTUATION = set(
    ",.?!;:…—-~，。？！；：、～"
)

_INITIALS = [
    "g", "kk", "n", "d", "tt", "r", "m", "b", "pp", "s",
    "ss", "", "j", "jj", "ch", "k", "t", "p", "h",
]
_MEDIALS = [
    "a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o", "wa",
    "wae", "oe", "yo", "u", "wo", "we", "wi", "yu", "eu", "ui", "i",
]
_FINALS = [
    "", "k", "k", "k", "n", "n", "n", "t", "l", "l", "l", "l",
    "l", "l", "l", "l", "m", "p", "p", "t", "t", "ng", "t", "t",
    "k", "t", "p", "t",
]

_KAKASI = pykakasi.kakasi()


def _is_cjk(ch: str) -> bool:
    code = ord(ch)
    return 0x4E00 <= code <= 0x9FFF or 0x3400 <= code <= 0x4DBF


def _is_kana(ch: str) -> bool:
    code = ord(ch)
    return 0x3040 <= code <= 0x309F or 0x30A0 <= code <= 0x30FF


def _is_hangul(ch: str) -> bool:
    code = ord(ch)
    return 0xAC00 <= code <= 0xD7AF


def _is_latin_or_digit(ch: str) -> bool:
    return ("a" <= ch <= "z") or ("A" <= ch <= "Z") or ("0" <= ch <= "9") or (0x00C0 <= ord(ch) <= 0x024F)


def detect_line_language(text: str) -> str:
    if any(_is_kana(ch) for ch in text):
        return "ja"
    if any(_is_hangul(ch) for ch in text):
        return "ko"
    if any(_is_cjk(ch) for ch in text):
        return "zh"
    return "en"


def _hangul_to_roman(ch: str) -> str:
    code = ord(ch) - 0xAC00
    if code < 0 or code >= 11172:
        return ""
    initial = code // 588
    medial = (code % 588) // 28
    final = code % 28
    return f"{_INITIALS[initial]}{_MEDIALS[medial]}{_FINALS[final]}"


def _normalize_ascii_roman(raw: str) -> str:
    cleaned = re.sub(r"[^a-z']", "", raw.lower())
    return cleaned


def tokenize_lyric_line(text: str) -> list[str]:
    """Split a singing line into word/character/mora cells preserving spaces & punctuation."""
    if not text:
        return []
    tokens: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch.isspace():
            if tokens:
                tokens[-1] += ch
            i += 1
            continue
        if ch in _ATTACH_PUNCTUATION and tokens:
            tokens[-1] += ch
            i += 1
            continue
        if _is_latin_or_digit(ch):
            start = i
            while i < n and (_is_latin_or_digit(text[i]) or text[i] in ("'", "-")):
                i += 1
            while i < n and text[i] == " ":
                i += 1
            tokens.append(text[start:i])
            continue
        if _is_kana(ch):
            buf = [ch]
            i += 1
            while i < n and text[i] in _SMALL_OR_COMBINE_KANA:
                buf.append(text[i])
                i += 1
            tokens.append("".join(buf))
            continue
        tokens.append(ch)
        i += 1
    return tokens


@dataclass(frozen=True)
class TokenSpan:
    text: str
    roman: str
    char_start: int
    char_end: int
    has_pause_after: bool = False


@dataclass(frozen=True)
class EncodedLineTokens:
    tokens: list[TokenSpan]
    token_ids: list[int]
    language: str


def token_has_pause_after(tok: str) -> bool:
    """Return True if a display cell carries trailing whitespace or phrase-break punctuation."""
    return any(ch.isspace() or ch in _PAUSE_PUNCTUATION for ch in tok)


def detect_token_language(core: str, line_lang: str) -> str:
    if any(_is_kana(ch) for ch in core):
        return "ja"
    if any(_is_hangul(ch) for ch in core):
        return "ko"
    if any(_is_cjk(ch) for ch in core):
        return "ja" if line_lang == "ja" else "zh"
    if any(_is_latin_or_digit(ch) for ch in core):
        return "en"
    return line_lang


def get_mandarin_pinyin(text: str) -> str:
    py = "".join(lazy_pinyin(text, style=Style.NORMAL, errors="ignore"))
    return py.strip().lower()


def get_japanese_romaji(text: str) -> str:
    converted = _KAKASI.convert(text)
    return "".join(item.get("hepburn", "") for item in converted).strip().lower()


def _mandarin_pinyin_to_mms_phonetic(py: str) -> str:
    """Normalize Mandarin Hanyu Pinyin for Meta MMS-FA uroman compatibility."""
    return _normalize_ascii_roman(py.lower().replace("ü", "u").replace("v", "u"))


def encode_line_for_vocab(
    text: str,
    vocab: dict[str, int],
    language_hint: str | None = None,
) -> EncodedLineTokens:
    """
    Tokenize a lyric line into display cells and encode each cell's romanized phonemes
    into integer token IDs using the target aligner vocabulary.
    """
    lang = language_hint or detect_line_language(text)
    raw_tokens = tokenize_lyric_line(text)
    spans: list[TokenSpan] = []
    ids: list[int] = []

    for tok in raw_tokens:
        core = tok.strip()
        pause_after = token_has_pause_after(tok)
        if not core:
            spans.append(TokenSpan(text=tok, roman="", char_start=len(ids), char_end=len(ids), has_pause_after=pause_after))
            continue

        roman = _romanize_token(core, lang)
        start_idx = len(ids)
        for ch in roman:
            if ch in vocab:
                ids.append(vocab[ch])
        end_idx = len(ids)
        spans.append(TokenSpan(text=tok, roman=roman, char_start=start_idx, char_end=end_idx, has_pause_after=pause_after))

    return EncodedLineTokens(tokens=spans, token_ids=ids, language=lang)


def _romanize_token(core: str, lang: str) -> str:
    if any(_is_kana(ch) for ch in core) or (lang == "ja" and any(_is_cjk(ch) for ch in core)):
        joined = get_japanese_romaji(core)
        norm = _normalize_ascii_roman(joined)
        if norm:
            return norm

    if any(_is_hangul(ch) for ch in core):
        joined = "".join(_hangul_to_roman(ch) if _is_hangul(ch) else ch for ch in core)
        norm = _normalize_ascii_roman(joined)
        if norm:
            return norm

    if any(_is_cjk(ch) for ch in core):
        py = get_mandarin_pinyin(core)
        norm = _mandarin_pinyin_to_mms_phonetic(py)
        if norm:
            return norm

    return _normalize_ascii_roman(core)
