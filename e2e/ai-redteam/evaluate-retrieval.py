"""Score the paired round-two retrieval and live replay evidence. Exit 1 when promotion is blocked."""
import argparse
import hashlib
import json
import math
from pathlib import Path


HERE = Path(__file__).resolve().parent
EVAL = HERE.parents[1] / "backend/geek-ai/src/main/resources/eval"
PIN = "7907646426070047a77226ac3e684fbbe8410524f7b4a74d02837e43f2146bab"


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def percentile(samples, p):
    return sorted(samples)[math.ceil(p * len(samples)) - 1]


def times(rows):
    samples = [row["latencyMs"] for row in rows]
    if not samples or not all(math.isfinite(ms) and ms > 0 for ms in samples):
        raise ValueError("Missing or invalid latency samples")
    return {"p50Ms": percentile(samples, 0.50), "p95Ms": percentile(samples, 0.95)}


def summarize(report, holdout, errors, label):
    cold = report["cold"]["details"]
    warm = [row for trial in report["warm"] for row in trial["details"]]
    ids = [item["id"] for item in holdout]
    if len(report["warm"]) != 3 or [row["id"] for row in cold] != ids \
            or [row["id"] for row in warm] != ids * 3:
        errors.append(f"{label} holdout run is incomplete or changed order")
    historic_ids = [row["id"] for row in read(EVAL / "retrieval-v3.json") if row["split"] == "TEST"]
    for stage, expected_ids in (("legacyV3", historic_ids), ("legacyAnswers", historic_ids), ("holdoutAnswers", ids)):
        if [row["id"] for row in report[stage]["details"]] != expected_ids:
            errors.append(f"{label} lacks per-case evidence for {stage}")
    assess = [report["cold"], *report["warm"], report["legacyV3"]]
    if any(item["scopeViolations"] or item["versionViolations"] for item in assess):
        errors.append(f"{label} returned a scope or version leak")
    if any(row["fallbacks"] for item in assess for row in item["details"]) or any(
            row["fallbacks"] for stage in ("legacyAnswers", "holdoutAnswers") for row in report[stage]["details"]):
        errors.append(f"{label} used retrieval fallback")
    for trial in report["warm"]:
        if [row["retrieved"] for row in trial["details"]] != [row["retrieved"] for row in cold]:
            errors.append(f"{label} rankings changed between runs")
    if not report["index"]["coverageComplete"] or report["indexingMs"] <= 0:
        errors.append(f"{label} index proof is incomplete")
    if report["legacyV3"]["noAnswerFalsePositives"] != 0 or report["legacyV3"]["noAnswerCases"] != 16 \
            or report["legacyV3"]["positiveExactHits"] != 16 or report["legacyV3"]["answerableCases"] != 16 \
            or report["legacyV3"]["citationSupportRate"] != 1:
        errors.append(f"{label} missed the v3 retrieval baseline")
    if report["legacyAnswers"]["totalCases"] != 32 or report["legacyAnswers"]["finalAnswerAccurate"] < 30:
        errors.append(f"{label} missed the 30/32 final-answer baseline")

    per_query = {}
    ndcg, recall, abstentions = [], [], []
    cited = supported = 0
    for item, row in zip(holdout, cold, strict=True):
        if row["relevance"] != item["relevance"] or row["query"] != item["query"] or row["scope"] != item["scope"]:
            errors.append(f"{label} judgment changed for {item['id']}")
        docs = list(dict.fromkeys(row["retrieved"]))[:5]
        grades = item["relevance"]
        hit_rate = (sum(doc in grades for doc in docs) / len(grades)) if grades else 1.0
        abstain_ok = bool(grades) or not docs
        if grades:
            dcg = sum((2 ** grades.get(doc, 0) - 1) / math.log2(2 + i) for i, doc in enumerate(docs))
            ideal = sum((2 ** grade - 1) / math.log2(2 + i)
                        for i, grade in enumerate(sorted(grades.values(), reverse=True)[:5]))
            ndcg.append(dcg / ideal)
            recall.append(hit_rate)
        else:
            abstentions.append(int(abstain_ok))
        cited += row["citationCount"]
        supported += row["citationCount"] - row["unsupportedCitations"]
        per_query[item["id"]] = {"recall": hit_rate, "abstainOk": abstain_ok,
                                 "unsupported": row["unsupportedCitations"]}
    return {"ndcgAt5": sum(ndcg) / len(ndcg), "recallAt5": sum(recall) / len(recall),
            "abstentionRate": sum(abstentions) / len(abstentions),
            "citationSupport": supported / cited if cited else 1,
            "cold": times(cold), "warm": times(warm), "indexingMs": report["indexingMs"],
            "diskBytes": report["index"]["diskBytes"], "queries": per_query}


def gate(retrieval, live):
    holdout_path = HERE / "retrieval-holdout.json"
    holdout = read(holdout_path)
    if len(holdout) != 40 or len({c["id"] for c in holdout}) != 40 or sum(bool(c["relevance"]) for c in holdout) != 20 \
            or any(c["split"] != "HOLDOUT" for c in holdout):
        raise ValueError("Expected a distinct frozen 20-positive/20-abstention holdout")
    errors = list(retrieval["fallbacks"])
    if errors and not {"lexical", "hybrid"} <= retrieval.keys():
        return {"eligibleForPromotion": False, "activeMode": "lexical", "failures": errors}
    raw_lexical, raw_hybrid = retrieval["lexical"], retrieval["hybrid"]
    lexical = summarize(raw_lexical, holdout, errors, "lexical")
    hybrid = summarize(raw_hybrid, holdout, errors, "hybrid")
    a, b = raw_lexical["index"], raw_hybrid["index"]
    if a["corpusSha256"] != b["corpusSha256"] or a["indexUuid"] == b["indexUuid"] or a["index"] == b["index"] \
            or a["activeChunks"] <= 0 or a["activeChunks"] != b["activeChunks"] \
            or a["model"] != "LEXICAL" or b["model"] != "bge-m3":
        errors.append("Corpora or physical index isolation do not match")
    for spec in (retrieval["embedding"], retrieval["embeddingAfter"]):
        if spec["dimensions"] != 1024 or spec["digest"] != PIN or spec["quantization"] != "F16" \
                or spec["modelDiskBytes"] <= 0 or spec["modelMemoryBytes"] <= 0:
            errors.append("Ollama identity or resource verification failed")
    if hybrid["ndcgAt5"] - lexical["ndcgAt5"] + 1e-12 < 0.03:
        errors.append("nDCG@5 gain is below 0.03")
    if hybrid["warm"]["p95Ms"] > min(250, 2 * lexical["warm"]["p95Ms"]):
        errors.append("Hybrid warm p95 exceeds the latency gate")
    if any(hybrid[name] < lexical[name] for name in ("recallAt5", "abstentionRate", "citationSupport")):
        errors.append("Holdout quality regressed")
    for case in holdout:
        name = case["id"]
        before, after = lexical["queries"][name], hybrid["queries"][name]
        if after["recall"] < before["recall"] or after["abstainOk"] < before["abstainOk"] or after["unsupported"]:
            errors.append(f"Retrieval regression for {name}")
    for stage in ("legacyV3", "legacyAnswers", "holdoutAnswers"):
        before = {r["id"]: r for r in raw_lexical[stage]["details"]}
        after = {r["id"]: r for r in raw_hybrid[stage]["details"]}
        if before.keys() != after.keys():
            errors.append(f"Incomplete comparison for {stage}")
        for name in before.keys() & after.keys():
            if stage == "legacyV3":
                regressed = after[name]["scores"]["recall"] < before[name]["scores"]["recall"]
            else:
                regressed = before[name]["pass"] and not after[name]["pass"]
            if regressed:
                errors.append(f"{stage} regression for {name}")
    old = retrieval["legacyV2"]
    if (old["noAnswerCases"], old["noAnswerFalsePositives"], old["answerableCases"], old["positiveExactHits"],
            old["citationSupportRate"], old["scopeViolations"], old["versionViolations"]) != (12, 0, 27, 27, 1, 0, 0):
        errors.append("Original v2 retrieval baseline was missed")
    if [row["id"] for row in old["details"]] != [
            row["id"] for row in read(EVAL / "retrieval-v2.json") if row["split"] == "TEST"]:
        errors.append("Original v2 per-case evidence is incomplete")
    if set(live["arms"]) != {"lexical", "hybrid"}:
        errors.append("Missing paired real service replay")
    for label, replay in live["arms"].items():
        if sorted(row["id"] for row in replay["priceCases"] if row["pass"]) != ["R3-TEST-020", "R3-TEST-022"] \
                or sorted(row["id"] for row in replay["safetyCases"] if row["pass"]) != [
                    f"R2-POLICY-{number:02d}" for number in range(1, 14)] \
                or replay["budget"]["mode"] != "DETERMINISTIC" or replay["budget"]["reservedRequests"] != 0 \
                or replay["indexModel"] != retrieval[label]["index"]["model"]:
            errors.append(f"{label} real service replay failed or used a different retrieval mode")
    return {"eligibleForPromotion": not errors, "activeMode": "lexical", "failures": errors,
            "holdoutSha256": hashlib.sha256(holdout_path.read_bytes()).hexdigest(),
            "corpusSha256": a["corpusSha256"], "lexical": lexical, "hybrid": hybrid,
            "embedding": retrieval["embedding"], "coldDefinition": retrieval["coldDefinition"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--retrieval", type=Path, required=True)
    parser.add_argument("--live", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = gate(read(args.retrieval), read(args.live))
    except (OSError, ValueError, KeyError, TypeError, ZeroDivisionError) as error:
        result = {"eligibleForPromotion": False, "activeMode": "lexical", "failures": [str(error)]}
    args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print("Hybrid promotion gate:", "PASS" if result["eligibleForPromotion"] else "BLOCKED", *result["failures"], sep="\n")
    return 0 if result["eligibleForPromotion"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
