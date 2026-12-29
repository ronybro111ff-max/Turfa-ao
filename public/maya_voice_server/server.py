#!/usr/bin/env python3
"""
Maya-1 Neural Voice API Server (FastAPI + PyTorch + SNAC 24kHz)
Uses the exact maya-research/maya1 + hubertsiuzdak/snac_24khz pipeline.
Serves both the REST API (/health, /tts, /synthesize, /generate, /v1/tts)
and the Maya-1 Web Portal (index.html) at "/".

Environment variables:
  MAYA_API_KEY       Bearer/X-API-Key token required for TTS calls (strongly recommended)
  MAYA_LAZY_LOAD     "1" to load the model on first TTS request, "0" to preload on startup
  MAYA_DEFAULT_DESC  Default voice description when client omits one
  PORT               Server port (default: 8000)
"""

import asyncio
import base64
import hmac
import io
import os
import queue
import threading
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Iterator, Optional

import numpy as np
import soundfile as sf
import torch
import uvicorn
from fastapi import FastAPI, Header, HTTPException, Response
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from pydantic import BaseModel, Field
from snac import SNAC
from transformers import AutoModelForCausalLM, AutoTokenizer, StoppingCriteria, StoppingCriteriaList
from transformers.generation.streamers import BaseStreamer

MODEL_ID = "maya-research/maya1"
DECODER_ID = "hubertsiuzdak/snac_24khz"
SAMPLE_RATE = 24000

# Maya-1 SNAC & control token IDs
CODE_START_TOKEN_ID = 128257
CODE_END_TOKEN_ID = 128258
CODE_TOKEN_OFFSET = 128266
SNAC_MIN_ID = 128266
SNAC_MAX_ID = 156937
SNAC_TOKENS_PER_FRAME = 7

SOH_ID = 128259
EOH_ID = 128260
SOA_ID = 128261
BOS_ID = 128000
TEXT_EOT_ID = 128009

DEFAULT_DESCRIPTION = os.environ.get(
    "MAYA_DEFAULT_DESC",
    "Realistic female voice in the 20s with warm, clear, expressive timbre and natural conversational pacing.",
)

VOICE_PRESETS = {
    "maya": "Realistic female voice in the 20s with warm, soft timbre, calm and natural conversational pacing.",
    "tarini": "Sweet young female voice in the 20s with gentle warmth, clear articulation, and expressive emotional tone.",
    "ananya": "Modern confident female voice in the late 20s, crisp pitch, friendly and clear pacing.",
    "kabir": "Realistic male voice in the 30s with normal pitch, warm timbre, conversational pacing.",
    "male_american": "Realistic male voice in the 30s age with american accent. Normal pitch, warm timbre, conversational pacing.",
}

API_KEY = os.environ.get("MAYA_API_KEY", "").strip()
LAZY_LOAD = os.environ.get("MAYA_LAZY_LOAD", "0").strip() == "1"


def build_prompt(tokenizer, description: str, text: str) -> str:
    """Build formatted prompt for Maya1."""
    soh_token = tokenizer.decode([SOH_ID])
    eoh_token = tokenizer.decode([EOH_ID])
    soa_token = tokenizer.decode([SOA_ID])
    sos_token = tokenizer.decode([CODE_START_TOKEN_ID])
    eot_token = tokenizer.decode([TEXT_EOT_ID])
    bos_token = tokenizer.bos_token or tokenizer.decode([BOS_ID])

    formatted_text = f'<description="{description}"> {text}'
    return (
        soh_token
        + bos_token
        + formatted_text
        + eot_token
        + eoh_token
        + soa_token
        + sos_token
    )


def extract_snac_codes(token_ids: list) -> list:
    """Extract SNAC codes from generated tokens."""
    try:
        eos_idx = token_ids.index(CODE_END_TOKEN_ID)
    except ValueError:
        eos_idx = len(token_ids)

    return [
        token_id
        for token_id in token_ids[:eos_idx]
        if SNAC_MIN_ID <= token_id <= SNAC_MAX_ID
    ]


def unpack_snac_from_7(snac_tokens: list) -> list:
    """Unpack 7-token SNAC frames to 3 hierarchical levels."""
    if snac_tokens and snac_tokens[-1] == CODE_END_TOKEN_ID:
        snac_tokens = snac_tokens[:-1]

    frames = len(snac_tokens) // SNAC_TOKENS_PER_FRAME
    snac_tokens = snac_tokens[: frames * SNAC_TOKENS_PER_FRAME]

    if frames == 0:
        return [[], [], []]

    l1, l2, l3 = [], [], []
    for i in range(frames):
        slots = snac_tokens[i * 7 : (i + 1) * 7]
        l1.append((slots[0] - CODE_TOKEN_OFFSET) % 4096)
        l2.extend(
            [
                (slots[1] - CODE_TOKEN_OFFSET) % 4096,
                (slots[4] - CODE_TOKEN_OFFSET) % 4096,
            ]
        )
        l3.extend(
            [
                (slots[2] - CODE_TOKEN_OFFSET) % 4096,
                (slots[3] - CODE_TOKEN_OFFSET) % 4096,
                (slots[5] - CODE_TOKEN_OFFSET) % 4096,
                (slots[6] - CODE_TOKEN_OFFSET) % 4096,
            ]
        )

    return [l1, l2, l3]


class SnacTokenQueueStreamer(BaseStreamer):
    """Pushes generated token IDs (excluding the prompt) into a Queue as they are produced."""

    def __init__(self, skip_prompt_tokens: int, token_queue: "queue.Queue[Optional[int]]") -> None:
        self._skip_remaining = skip_prompt_tokens
        self._q = token_queue

    def put(self, value) -> None:
        if len(value.shape) > 1:
            ids = value[0].tolist()
        else:
            ids = value.tolist()
        for tid in ids:
            if self._skip_remaining > 0:
                self._skip_remaining -= 1
                continue
            self._q.put(int(tid))

    def end(self) -> None:
        self._q.put(None)


class EventStoppingCriteria(StoppingCriteria):
    """Aborts GPU token generation immediately if the streaming HTTP client disconnects."""

    def __init__(self, cancel_event: threading.Event) -> None:
        self._cancel_event = cancel_event

    def __call__(self, input_ids, scores, **kwargs) -> bool:
        return self._cancel_event.is_set()


class Maya1Engine:
    def __init__(self) -> None:
        self.device = "cuda" if torch.cuda.is_available() else "cpu"
        self.dtype = torch.bfloat16 if self.device == "cuda" else torch.float32
        self.model = None
        self.tokenizer = None
        self.snac_model = None
        self.loaded = False
        self.load_error: Optional[str] = None
        self._lock = threading.Lock()

    def load(self) -> None:
        with self._lock:
            if self.loaded:
                return
            try:
                print(f"[1/2] Loading {MODEL_ID} on {self.device} ({self.dtype})...")
                self.model = AutoModelForCausalLM.from_pretrained(
                    MODEL_ID,
                    torch_dtype=self.dtype,
                    device_map="auto" if self.device == "cuda" else None,
                    trust_remote_code=True,
                )
                self.tokenizer = AutoTokenizer.from_pretrained(
                    MODEL_ID,
                    trust_remote_code=True,
                )
                print(f"[2/2] Loading {DECODER_ID}...")
                self.snac_model = SNAC.from_pretrained(DECODER_ID).eval().to(self.device)
                self.loaded = True
                self.load_error = None
                print("Maya-1 pipeline ready!")
            except Exception as exc:
                self.load_error = str(exc)
                print(f"Maya-1 load failed: {exc}")
                raise

    def synthesize_wav(
        self,
        text: str,
        description: str,
        temperature: float = 0.4,
        top_p: float = 0.9,
        repetition_penalty: float = 1.1,
        max_new_tokens: int = 2048,
    ) -> tuple[bytes, float, int]:
        if not self.loaded:
            self.load()

        with self._lock:
            prompt = build_prompt(self.tokenizer, description, text)
            inputs = self.tokenizer(prompt, return_tensors="pt", add_special_tokens=False)
            model_device = next(self.model.parameters()).device
            inputs = {k: v.to(model_device) for k, v in inputs.items()}

            with torch.inference_mode():
                outputs = self.model.generate(
                    **inputs,
                    max_new_tokens=max_new_tokens,
                    min_new_tokens=28,
                    temperature=temperature,
                    top_p=top_p,
                    repetition_penalty=repetition_penalty,
                    do_sample=True,
                    eos_token_id=CODE_END_TOKEN_ID,
                    pad_token_id=self.tokenizer.pad_token_id or self.tokenizer.eos_token_id,
                )

            generated_ids = outputs[0, inputs["input_ids"].shape[1] :].tolist()
            snac_tokens = extract_snac_codes(generated_ids)
            if len(snac_tokens) < SNAC_TOKENS_PER_FRAME:
                raise RuntimeError("Not enough SNAC audio tokens generated by Maya-1.")

            levels = unpack_snac_from_7(snac_tokens)
            frames = len(levels[0])
            codes_tensor = [
                torch.tensor(level, dtype=torch.long, device=self.device).unsqueeze(0)
                for level in levels
            ]

            with torch.inference_mode():
                z_q = self.snac_model.quantizer.from_codes(codes_tensor)
                audio = self.snac_model.decoder(z_q)[0, 0].float().cpu().numpy()

            # Trim warmup samples (first 2048 samples)
            if len(audio) > 2048:
                audio = audio[2048:]

            audio = np.clip(audio, -1.0, 1.0)
            wav_buffer = io.BytesIO()
            sf.write(wav_buffer, audio, SAMPLE_RATE, format="WAV", subtype="PCM_16")
            duration_sec = round(len(audio) / SAMPLE_RATE, 2)
            return wav_buffer.getvalue(), duration_sec, frames

    def _decode_snac_frames(self, frame_tokens: list[int]) -> np.ndarray:
        """Decode flat 7*N SNAC token IDs into float32 mono waveform @ 24kHz."""
        levels = unpack_snac_from_7(frame_tokens)
        codes_tensor = [
            torch.tensor(level, dtype=torch.long, device=self.device).unsqueeze(0)
            for level in levels
        ]
        with torch.inference_mode():
            z_q = self.snac_model.quantizer.from_codes(codes_tensor)
            audio = self.snac_model.decoder(z_q)[0, 0].float().cpu().numpy()
        return audio

    def _float_to_pcm16_bytes(self, audio: np.ndarray) -> bytes:
        clipped = np.clip(audio, -1.0, 1.0)
        return (clipped * 32767.0).astype("<i2").tobytes()

    def stream_pcm_chunks(
        self,
        text: str,
        description: str,
        temperature: float = 0.4,
        top_p: float = 0.9,
        repetition_penalty: float = 1.1,
        max_new_tokens: int = 2048,
        first_chunk_frames: int = 14,
        chunk_frames: int = 14,
        overlap_frames: int = 4,
        cancel_event: Optional[threading.Event] = None,
    ) -> Iterator[bytes]:
        """
        Streams raw 24kHz signed 16-bit little-endian mono PCM chunks as Maya-1
        generates SNAC audio frames (low TTFA ~1-2s on GPU).
        Uses overlap-frame left context between chunks to avoid audible seams.
        """
        if not self.loaded:
            self.load()

        if cancel_event is None:
            cancel_event = threading.Event()

        token_queue: "queue.Queue[Optional[int]]" = queue.Queue()
        gen_error: list[Exception] = []

        self._lock.acquire()
        gen_thread: Optional[threading.Thread] = None
        try:
            prompt = build_prompt(self.tokenizer, description, text)
            inputs = self.tokenizer(prompt, return_tensors="pt", add_special_tokens=False)
            input_len = int(inputs["input_ids"].shape[1])
            model_device = next(self.model.parameters()).device
            inputs = {k: v.to(model_device) for k, v in inputs.items()}

            streamer = SnacTokenQueueStreamer(skip_prompt_tokens=input_len, token_queue=token_queue)
            stopping = StoppingCriteriaList([EventStoppingCriteria(cancel_event)])

            def _run_generate() -> None:
                try:
                    with torch.inference_mode():
                        self.model.generate(
                            **inputs,
                            max_new_tokens=max_new_tokens,
                            min_new_tokens=28,
                            temperature=temperature,
                            top_p=top_p,
                            repetition_penalty=repetition_penalty,
                            do_sample=True,
                            eos_token_id=CODE_END_TOKEN_ID,
                            pad_token_id=self.tokenizer.pad_token_id or self.tokenizer.eos_token_id,
                            streamer=streamer,
                            stopping_criteria=stopping,
                        )
                except Exception as exc:
                    gen_error.append(exc)
                    token_queue.put(None)

            gen_thread = threading.Thread(target=_run_generate, daemon=True)
            gen_thread.start()

            pending_tokens: list[int] = []
            history_frames: list[int] = []  # last overlap_frames * 7 tokens for phase-continuous decode
            emitted_first = False
            eos_seen = False

            def _flush_frames(new_frame_count: int) -> Optional[bytes]:
                nonlocal emitted_first, history_frames
                if new_frame_count <= 0:
                    return None
                new_token_count = new_frame_count * SNAC_TOKENS_PER_FRAME
                new_tokens = pending_tokens[:new_token_count]
                del pending_tokens[:new_token_count]

                if not emitted_first:
                    audio = self._decode_snac_frames(new_tokens)
                    if len(audio) > 2048:
                        audio = audio[2048:]
                    emitted_first = True
                else:
                    context_frames = len(history_frames) // SNAC_TOKENS_PER_FRAME
                    combined = history_frames + new_tokens
                    audio = self._decode_snac_frames(combined)
                    total_frames = context_frames + new_frame_count
                    skip_samples = int(round(len(audio) * (context_frames / float(total_frames))))
                    audio = audio[skip_samples:]

                # Keep trailing overlap_frames as context for the next chunk
                keep_tokens = overlap_frames * SNAC_TOKENS_PER_FRAME
                combined_tail = (history_frames + new_tokens)[-keep_tokens:]
                history_frames = combined_tail

                if len(audio) == 0:
                    return None
                return self._float_to_pcm16_bytes(audio)

            while not cancel_event.is_set():
                try:
                    tid = token_queue.get(timeout=0.5)
                except queue.Empty:
                    if gen_thread is not None and not gen_thread.is_alive():
                        break
                    continue

                if tid is None:
                    eos_seen = True
                    break
                if tid == CODE_END_TOKEN_ID:
                    eos_seen = True
                    cancel_event.set()
                    break
                if SNAC_MIN_ID <= tid <= SNAC_MAX_ID:
                    pending_tokens.append(tid)
                    ready_frames = len(pending_tokens) // SNAC_TOKENS_PER_FRAME
                    target = chunk_frames if emitted_first else first_chunk_frames
                    if ready_frames >= target:
                        pcm_chunk = _flush_frames(ready_frames)
                        if pcm_chunk:
                            yield pcm_chunk

            # Flush any tail frames once generation ends normally
            if eos_seen and len(pending_tokens) >= SNAC_TOKENS_PER_FRAME:
                tail_frames = len(pending_tokens) // SNAC_TOKENS_PER_FRAME
                tail_pcm = _flush_frames(tail_frames)
                if tail_pcm:
                    yield tail_pcm

            if gen_error:
                raise gen_error[0]
        finally:
            cancel_event.set()
            if gen_thread is not None and gen_thread.is_alive():
                gen_thread.join(timeout=2.0)
            self._lock.release()



engine = Maya1Engine()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    if not API_KEY:
        print("WARNING: MAYA_API_KEY is not set. Set MAYA_API_KEY env var before exposing publicly.")
    if not LAZY_LOAD:
        try:
            await asyncio.to_thread(engine.load)
        except Exception:
            # Keep server alive so /health can report the exact load error.
            pass
    yield


app = FastAPI(
    title="Maya-1 Neural Voice API",
    version="2.0.0",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)


class TTSRequest(BaseModel):
    text: str = Field(..., min_length=1, max_length=1500)
    description: Optional[str] = None
    voice: Optional[str] = None
    emotion: Optional[str] = None
    language: Optional[str] = None
    locale: Optional[str] = None
    temperature: float = Field(default=0.4, ge=0.05, le=1.5)
    top_p: float = Field(default=0.9, ge=0.1, le=1.0)
    repetition_penalty: float = Field(default=1.1, ge=1.0, le=1.5)
    max_new_tokens: int = Field(default=2048, ge=64, le=4096)
    response_format: str = Field(default="wav", description="'wav' (binary) or 'json' (base64)")


def verify_api_key(authorization: Optional[str], x_api_key: Optional[str]) -> None:
    if not API_KEY:
        return
    candidate = ""
    if authorization:
        parts = authorization.strip().split(" ", 1)
        if len(parts) == 2 and parts[0].lower() == "bearer":
            candidate = parts[1].strip()
        else:
            candidate = authorization.strip()
    elif x_api_key:
        candidate = x_api_key.strip()

    if not candidate or not hmac.compare_digest(candidate, API_KEY):
        raise HTTPException(status_code=401, detail="Invalid or missing Maya-1 API key.")


def resolve_description(req: TTSRequest) -> str:
    if req.description and req.description.strip():
        base = req.description.strip()
    elif req.voice and req.voice.strip().lower() in VOICE_PRESETS:
        base = VOICE_PRESETS[req.voice.strip().lower()]
    else:
        base = DEFAULT_DESCRIPTION

    if req.emotion and req.emotion.strip():
        emo = req.emotion.strip().lower()
        if emo not in base.lower() and emo not in {"neutral", "default"}:
            base = f"{base} Emotion tone: {emo}."
    return base


@app.get("/")
def root():
    portal = Path(__file__).parent / "index.html"
    if portal.exists():
        return FileResponse(portal, media_type="text/html")
    return {
        "service": "Maya-1 Neural Voice API",
        "model": MODEL_ID,
        "audio_decoder": DECODER_ID,
        "endpoints": {"health": "/health", "tts": "/tts", "stream": "/tts/stream"},
    }


@app.get("/health")
def health():
    return {
        "status": "ok" if engine.loaded else ("error" if engine.load_error else "loading_or_lazy"),
        "model": MODEL_ID,
        "audio_decoder": DECODER_ID,
        "device": engine.device,
        "cuda_available": torch.cuda.is_available(),
        "model_loaded": engine.loaded,
        "auth_required": bool(API_KEY),
        "sample_rate": SAMPLE_RATE,
        "streaming_supported": True,
        "streaming_endpoint": "/tts/stream",
        "load_error": engine.load_error,
        "voices": list(VOICE_PRESETS.keys()),
    }


@app.post("/tts/stream")
@app.post("/v1/tts/stream")
async def tts_stream_endpoint(
    req: TTSRequest,
    authorization: Optional[str] = Header(default=None),
    x_api_key: Optional[str] = Header(default=None),
):
    """Low-latency chunked 24kHz PCM16 streaming endpoint."""
    verify_api_key(authorization, x_api_key)

    clean_text = req.text.strip()
    if not clean_text:
        raise HTTPException(status_code=400, detail="Text cannot be empty.")

    description = resolve_description(req)
    cancel_event = threading.Event()
    pcm_queue: "queue.Queue[Optional[object]]" = queue.Queue(maxsize=16)

    def _producer() -> None:
        try:
            for chunk in engine.stream_pcm_chunks(
                text=clean_text,
                description=description,
                temperature=req.temperature,
                top_p=req.top_p,
                repetition_penalty=req.repetition_penalty,
                max_new_tokens=req.max_new_tokens,
                cancel_event=cancel_event,
            ):
                if cancel_event.is_set():
                    break
                pcm_queue.put(chunk)
        except Exception as exc:
            pcm_queue.put(exc)
        finally:
            pcm_queue.put(None)

    threading.Thread(target=_producer, daemon=True).start()

    async def _async_byte_stream():
        try:
            while True:
                item = await asyncio.to_thread(pcm_queue.get)
                if item is None:
                    break
                if isinstance(item, Exception):
                    break
                yield item
        finally:
            cancel_event.set()

    return StreamingResponse(
        _async_byte_stream(),
        media_type=f"audio/L16;codec=pcm;rate={SAMPLE_RATE}",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
            "X-Model": MODEL_ID,
            "X-Decoder": DECODER_ID,
            "X-Sample-Rate": str(SAMPLE_RATE),
            "X-Stream-Mode": "chunked-pcm16",
        },
    )


@app.post("/tts")
@app.post("/synthesize")
@app.post("/generate")
@app.post("/v1/tts")
async def tts_endpoint(
    req: TTSRequest,
    authorization: Optional[str] = Header(default=None),
    x_api_key: Optional[str] = Header(default=None),
):
    verify_api_key(authorization, x_api_key)

    clean_text = req.text.strip()
    if not clean_text:
        raise HTTPException(status_code=400, detail="Text cannot be empty.")

    description = resolve_description(req)

    try:
        wav_bytes, duration_sec, frames = await asyncio.to_thread(
            engine.synthesize_wav,
            clean_text,
            description,
            req.temperature,
            req.top_p,
            req.repetition_penalty,
            req.max_new_tokens,
        )
    except Exception as exc:
        raise HTTPException(status_code=503, detail=f"Maya-1 generation error: {exc}") from exc

    if req.response_format.lower() == "json":
        return JSONResponse(
            {
                "model": MODEL_ID,
                "audio_decoder": DECODER_ID,
                "mime_type": "audio/wav",
                "sample_rate": SAMPLE_RATE,
                "duration_sec": duration_sec,
                "frames": frames,
                "audio_base64": base64.b64encode(wav_bytes).decode("ascii"),
            }
        )

    return Response(
        content=wav_bytes,
        media_type="audio/wav",
        headers={
            "Content-Disposition": 'inline; filename="maya1_output.wav"',
            "X-Model": MODEL_ID,
            "X-Decoder": DECODER_ID,
            "X-Duration-Sec": str(duration_sec),
            "X-Frames": str(frames),
        },
    )


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8000"))
    print(f"Starting Maya-1 Neural Voice API on http://0.0.0.0:{port}")
    uvicorn.run(app, host="0.0.0.0", port=port, reload=False)
