#!/usr/bin/env python3
"""Sums up DiceRun's results.jsonl and raw.jsonl (#735): per model and mode, as a Markdown table.

usage: summarise.py <run folder>...

Per model and mode: conversations asked, those that failed (no answer Mail could read after Embabel's tries) or gave
nothing, propositions kept (quote found in the mail) and left out by why, kept ones of the German and French
conversations written in English (by their words: read them), kept ones with a number no message has, model calls,
answers that weren't JSON or were cut off, and the median and longest time a conversation took. Invented facts are a
reader's count: read the propositions.
"""
import json, re, statistics, sys
from collections import defaultdict, Counter

EN = re.compile(r"\b(the|is|are|and|for|has|have|will|you|that|of|to)\b", re.I)
OWN = {"german": re.compile(r"\b(der|die|das|ist|und|für|nicht|ein|eine|sie|ich|wird|zu|mit)\b", re.I),
       "french": re.compile(r"\b(le|la|les|est|et|pour|une|un|des|vous|il|elle|à|du)\b", re.I)}

def english_in(conv, text):
    """A proposition of the German or French conversation in English: English words and none of the conversation's."""
    own = OWN.get(conv)
    return bool(own) and len(EN.findall(text)) >= 2 and not own.search(text)

rows = defaultdict(lambda: defaultdict(list))
raw = defaultdict(Counter)
for folder in sys.argv[1:]:
    for line in open(f"{folder}/results.jsonl", encoding="utf-8"):
        r = json.loads(line)
        rows[(r["model"], r["mode"])]["r"].append(r)
    try:
        for line in open(f"{folder}/raw.jsonl", encoding="utf-8"):
            c = json.loads(line)
            model, mode = c["tag"].split("|")[:2]
            k = (model, mode)
            raw[k]["calls"] += 1
            if c.get("finish") == "length": raw[k]["cut"] += 1
            content = c.get("content")
            if content is None: raw[k]["none"] += 1; continue
            try: json.loads(content)
            except ValueError: raw[k]["notjson"] += 1
    except FileNotFoundError:
        pass

print("| model | mode | convs | failed | empty | kept | left out (why) | other language | unknown number | calls | not JSON / cut | median s | longest s |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
for (model, mode), d in sorted(rows.items()):
    rs = d["r"]
    failed = sum(1 for r in rs if "error" in r)
    empty = sum(1 for r in rs if "error" not in r and not r["propositions"])
    kept = sum(len(r["propositions"]) for r in rs)
    why = Counter(x["why"] for r in rs for x in r["dropped"])
    if mode == "dice":
        why["no quote"] += 0
    own = [p for r in rs if r["conv"] in OWN for p in r["propositions"]]
    other = f'{sum(1 for r in rs if r["conv"] in OWN for p in r["propositions"] if english_in(r["conv"], p["text"]))} of {len(own)}'
    unknown = sum(1 for r in rs for p in r["propositions"] if p.get("unknownNumbers"))
    noquote = sum(1 for r in rs for p in r["propositions"] if not p.get("quoteOk"))
    ms = [r["ms"] / 1000 for r in rs if "error" not in r]
    k = (model, mode)
    left = ", ".join(f"{n} {w}" for w, n in why.most_common() if n) or "0"
    if mode == "dice": left = f"(not checked; {noquote} with no quote in the mail)"
    print(f"| {model.split(':')[-1]} | {mode} | {len(rs)} | {failed} | {empty} | {kept} | {left} | {other} | {unknown} | {raw[k]['calls']} | {raw[k]['notjson']} / {raw[k]['cut']} | "
          f"{statistics.median(ms) if ms else 0:.0f} | {max(ms) if ms else 0:.0f} |")
