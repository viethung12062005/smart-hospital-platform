"""AI-34: only the Gemini provider sends thought signatures back."""

from shp_ai.llm_config import providers_from
from shp_ai.settings import Settings


def test_only_gemini_sends_thought_signatures() -> None:
    settings = Settings(
        shp_env="dev",
        deepseek_api_key="k",
        gemini_api_key="k",
        ollama_url="http://localhost:11434",
        ollama_embed_only=False,
    )

    flags = {p.name: p._thought_signatures for p in providers_from(settings)}  # type: ignore[attr-defined]

    assert flags == {"deepseek": False, "gemini": True, "ollama": False}
