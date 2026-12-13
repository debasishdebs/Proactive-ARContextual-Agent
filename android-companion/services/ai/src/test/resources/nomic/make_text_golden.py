#!/usr/bin/env python3
"""Generates text_tokenizer_golden.json for NomicWordPiece (WP-D7c C1).

Usage: venv-nomic/bin/python make_text_golden.py <tokenizer.json> <out.json>
Reference: HF `tokenizers` (Rust) pinned below, nomic-ai/nomic-embed-text-v1.5 @ e9b6763 tokenizer.json,
truncation 512, no padding. All strings are SYNTHETIC. A lone surrogate is replaced by U+FFFD before encoding
(the Kotlin tokenizer does the same), so the oracle is generated from the sanitised string.
"""
import json, sys, tokenizers

PINNED = "0.22.2"
assert tokenizers.__version__ == PINNED, tokenizers.__version__

tok = tokenizers.Tokenizer.from_file(sys.argv[1])
tok.enable_truncation(512)

def sanitise(s):
    # UTF-16 view of the string (as Kotlin sees it): valid pairs become one code point, lone surrogates U+FFFD.
    return s.encode("utf-16-le", "surrogatepass").decode("utf-16-le", "replace")

P = "search_document: "
Q = "search_query: "
cases = [
    "the quick brown fox jumps over the lazy dog",
    "Hello, World! This is a Test.",
    "UPPERCASE and lowercase and MiXeD CaSe",
    P + "Meeting notes about the quarterly garden budget",
    Q + "where did I park the blue bicycle",
    P, Q, "", "   ", "\t\n\r  \t",
    "price: $5 + tax = $5.50 <approx> ^caret `tick` |pipe| ~tilde~",
    "wait... what?! (really) [maybe] {no} -- yes; ok: done/finished @home #tag 100% & more_under\\score",
    "3 apples, 12 oranges, 4.5kg of rice, 10km run, 2026-12-07 at 09:30",
    "version 1.2.3-beta2 build 000451",
    "caf\u00e9 na\u00efve fa\u00e7ade r\u00e9sum\u00e9 Cr\u00e8me Br\u00fbl\u00e9e \u00dcber \u00c5ngstr\u00f6m",
    "e\u0301cole (combining acute) and n\u0303 and o\u0308",
    "\u0391\u03a3\u0391 \u039f\u0394\u039f\u03a3 \u03a3\u03bf\u03c6\u03af\u03b1 \u03c3\u03c2",
    "\u0391\u0392\u0393 \u03b1\u03b2\u03b3 \u0394\u03b5\u03bb\u03c4\u03b1\u03c2",
    "Stra\u00dfe gro\u00df \u1e9e",
    "\u0130stanbul \u0131\u0131 I i \u0130",
    "\u4eca\u5929\u5929\u6c14\u5f88\u597d",
    "mix \u4e2d\u6587abc\u6f22\u5b57def \u3053\u3093\u306b\u3061\u306f \ud55c\uae00",
    "\u5ee0\u3400\u4dbf\u4dc0\u9fff\ua000",
    "\U00020000\U0002a6df\U0002a700\U0002b73f\U0002b740\U0002b81f\U0002b820\U0002b81f\U0002b920\U0002ceaf\U0002ceb0",
    "a\U0002b81fb \U0002b820 \U0002b91f \U0002b920 x\U0002b920y",
    "\uf900\ufaff\U0002f800\U0002fa1f\U0002fa20",
    "grinning \U0001f600 face and rocket\U0001f680launch",
    "\U0001f600",
    "word\U0001f600 \U0001f600word \U0001f468\u200d\U0001f469\u200d\U0001f467 family \U0001f44d\U0001f3fd thumbs",
    "flag \U0001f1ee\U0001f1f3 and keycap 1\ufe0f\u20e3",
    "[CLS] hello [SEP]",
    "a[MASK]b and [MASK][MASK] and [PAD] [UNK]",
    "[mask] [Cls] [ SEP ] [SEP][SEP] x[CLS]y",
    P + "literal [CLS] and [SEP] inside",
    "ctrl\u0001char\u0002s and bell\u0007 and del\u007f gone",
    "form\u000bfeed\u000c and nel\u0085 test",
    "zero\u200bwidth\u200cjoiner\u200dtest bom\ufeffhere soft\u00adhyphen",
    "private\ue000use\uf8ff area",
    "hel\u0378lo unassigned \u0379 and \U000e0080 and \U0003fffd",
    "tag\U000e0041chars",
    "nbsp\u00a0here ideographic\u3000space en\u2002em\u2003thin\u2009 line\u2028sep para\u2029sep",
    "tab\tseparated\tvalues\nnew line\r\nwindows",
    "replacement \ufffd char and \ufffd\ufffd double",
    "lone high \ud800 surrogate and lone low \udc00 here",
    "pair \ud83d\ude00 fine but \ud83d broken and trailing \ude00",
    "\u0928\u092e\u0938\u094d\u0924\u0947 \u0926\u0941\u0928\u093f\u092f\u093e",
    "\u0c28\u0c2e\u0c38\u0c4d\u0c15\u0c3e\u0c30\u0c02 \u0c2a\u0c4d\u0c30\u0c2a\u0c02\u0c1a\u0c02",
    "\u0627\u0644\u0633\u0644\u0627\u0645 \u0639\u0644\u064a\u0643\u0645 \u05e9\u05dc\u05d5\u05dd",
    "\u00ab guillemets \u00bb \u201cquotes\u201d \u2018single\u2019 \u2014 em dash \u2013 en dash \u2026 ellipsis",
    "\u20ac100 \u00a350 \u00a5200 \u00a9 \u00ae \u2122 \u00b0C \u00b1 \u00d7 \u00f7",
    "\u00bd \u00b2 \u2460 \u2167 \u2155 \u0663 \u0967",
    "\ufb01nd \ufb02ow \u2126 \u212b \u1e0b\u0323",
    "x" * 100,
    "x" * 101,
    "a " + "x" * 99 + " b",
    "\U0001f600" * 100,
    "\U0001f600" * 101,
    "\U00020000" * 100,
    "q" * 250,
    "unbelievably uncharacteristically internationalization antidisestablishmentarianism",
    "pneumonoultramicroscopicsilicovolcanoconiosis floccinaucinihilipilification",
    "zzzzzzzzzz qqqqqxxxx xylophone",
    "see you at 5pm. Bring snacks (chips, dip) & drinks!!!",
    "!!!??? ,,, ... ;;; ::: --- ___ ((())) [[[]]] {{{}}}",
    "'quoted' \"double\" `back` \\slash/ |bar|",
    "UPPER\u00c9 \u00c9\u00c9\u00c9 \u00d1 \u00d6\u00dc\u00c4",
    "hello\u2003world\u00a0again",
    "a" * 3 + "\u0301" * 5 + "b",
    "ﬃ ŉ ǆ ǅ Ǆ ß ẞ",
    "\u1100\u1161\u11a8 \uac00 \u1112\u1161\u11ab",
    "mixed \u0420\u0443\u0441\u0441\u043a\u0438\u0439 \u0442\u0435\u043a\u0441\u0442 and English",
    "Dr. Smith's 3rd-floor office isn't open; it's 10:15 a.m.",
    "line one\nline two\n\nline four\twith tab",
    "the " * 509,
    "the " * 510,
    "the " * 511,
    "the " * 600,
    "the quick brown fox. " * 120,
    P + "the " * 520,
    "\u4e2d" * 600,
]

out = []
for t in cases:
    s = sanitise(t)
    ids = tok.encode(s).ids
    out.append({"text": t, "ids": ids})

hdr = {
    "tokenizers_version": tokenizers.__version__,
    "tokenizer": "nomic-ai/nomic-embed-text-v1.5@e9b6763023c676ca8431644204f50c2b100d9aab tokenizer.json",
    "truncation": 512,
    "vocab_sha256": "07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3",
    "cases": out,
}
with open(sys.argv[2], "w") as f:
    json.dump(hdr, f, ensure_ascii=True)
print(len(out), "cases", sum(len(c["ids"]) for c in out), "ids")
