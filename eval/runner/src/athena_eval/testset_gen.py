from __future__ import annotations

import argparse
import sys
from pathlib import Path

from langfuse import Langfuse

from .metrics_ragas import build_ragas_models, load_ragas_model_config
from .models import RagasModelConfig


def generate_and_upload_testset(
    docs_dir: Path,
    dataset_name: str,
    testset_size: int,
    ragas_config: RagasModelConfig,
) -> None:
    from langchain_core.documents import Document
    from ragas.testset import TestsetGenerator

    docs: list[Document] = []
    for path in sorted(docs_dir.rglob("*")):
        if path.is_file() and path.suffix.lower() in {".md", ".txt"}:
            docs.append(
                Document(
                    page_content=path.read_text(encoding="utf-8"),
                    metadata={"source": str(path.relative_to(docs_dir))},
                )
            )
    if not docs:
        raise ValueError(f"目录下未找到 .md 或 .txt 文档: {docs_dir}")

    llm, embeddings = build_ragas_models(ragas_config)
    generator = TestsetGenerator(llm=llm, embedding_model=embeddings)
    dataset = generator.generate_with_langchain_docs(docs, testset_size=testset_size)

    langfuse = Langfuse()
    langfuse.create_dataset(name=dataset_name)
    for row in dataset.to_pandas().to_dict(orient="records"):
        query = str(row.get("user_input") or "").strip()
        if not query:
            continue
        langfuse.create_dataset_item(
            dataset_name=dataset_name,
            input={"query": query},
            expected_output={
                "expected_answerable": True,
                "reference_answer": str(row.get("reference") or ""),
                "expected_evidence": [],
            },
            metadata={"source": "ragas_testset_generator"},
        )
    langfuse.flush()


def main() -> None:
    parser = argparse.ArgumentParser(description="使用 Ragas 合成 RAG 评测集并推送到 Langfuse Dataset")
    parser.add_argument("--docs-dir", required=True, type=Path)
    parser.add_argument("--dataset-name", required=True)
    parser.add_argument("--testset-size", type=int, default=20)
    args = parser.parse_args()

    try:
        ragas_config = load_ragas_model_config()
    except ValueError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        sys.exit(1)

    generate_and_upload_testset(
        docs_dir=args.docs_dir,
        dataset_name=args.dataset_name,
        testset_size=args.testset_size,
        ragas_config=ragas_config,
    )


if __name__ == "__main__":
    main()
