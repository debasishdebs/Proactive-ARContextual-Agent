#!/usr/bin/env python3
"""Reference raw pooled 768 vector (mean pooling, attention mask, batch size 1, no padding) for ONE synthetic sentence, for OnnxTextEmbedder.
Usage: venv-nomic/bin/python make_text_reference.py <tokenizer.json> <model_quantized.onnx> <out.json>"""
import json, sys, numpy as np, onnxruntime as ort, tokenizers
TEXT = "search_document: The synthetic lighthouse keeper repaired seven blue lanterns before the storm arrived."
tok = tokenizers.Tokenizer.from_file(sys.argv[1]); tok.enable_truncation(512)
ids = np.array([tok.encode(TEXT).ids], dtype=np.int64)
s = ort.InferenceSession(sys.argv[2], providers=["CPUExecutionProvider"])
feed = {"input_ids": ids, "attention_mask": np.ones_like(ids)}
if "token_type_ids" in [i.name for i in s.get_inputs()]: feed["token_type_ids"] = np.zeros_like(ids)
h = s.run(["last_hidden_state"], feed)[0]
pooled = h[0].mean(axis=0)
json.dump({"text": TEXT, "onnxruntime_version": ort.__version__, "ids": ids[0].tolist(), "pooled": [float(x) for x in pooled]}, open(sys.argv[3], "w"))
print(h.shape, ids.shape)
