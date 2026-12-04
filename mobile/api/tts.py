"""Ultron's voice for the phone: the same Microsoft neural voice the laptop uses (edge-tts),
returned as MP3. The phone adds the metallic Ultron effect while playing it.

POST /api/tts  {"text": "...", "voice": "en-US-ChristopherNeural", "pitch": -12, "rate": -6}
Header x-ultron-key must match APP_PASSWORD.
"""

import asyncio
import hashlib
import hmac
import json
import os
import re
from http.server import BaseHTTPRequestHandler

import edge_tts

VOICES = {
    "en-US-ChristopherNeural", "en-US-GuyNeural", "en-US-EricNeural", "en-US-RogerNeural", "en-US-SteffanNeural",
    "en-GB-RyanNeural", "en-GB-ThomasNeural", "en-IN-PrabhatNeural", "hi-IN-MadhurNeural",
    # translator voices (male, Indian + common languages)
    "mr-IN-ManoharNeural", "gu-IN-NiranjanNeural", "ta-IN-ValluvarNeural", "te-IN-MohanNeural", "kn-IN-GaganNeural",
    "ml-IN-MidhunNeural", "bn-IN-BashkarNeural", "ur-IN-SalmanNeural", "es-ES-AlvaroNeural", "fr-FR-HenriNeural",
    "de-DE-ConradNeural", "ar-SA-HamedNeural", "ja-JP-KeitaNeural", "zh-CN-YunxiNeural",
}
DEFAULT = "en-US-ChristopherNeural"


def _same(a: str, b: str) -> bool:
    return hmac.compare_digest(hashlib.sha256(a.encode()).digest(), hashlib.sha256(b.encode()).digest())


async def _synth(text: str, voice: str, pitch: int, rate: int) -> bytes:
    out = bytearray()
    comm = edge_tts.Communicate(text, voice, rate=f"{rate:+d}%", pitch=f"{pitch:+d}Hz")
    async for chunk in comm.stream():
        if chunk["type"] == "audio":
            out += chunk["data"]
    return bytes(out)


class handler(BaseHTTPRequestHandler):
    def _fail(self, code: int, msg: str) -> None:
        body = json.dumps({"error": msg}).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:  # warm-up ping from the app when Ultron wakes
        self.send_response(204)
        self.end_headers()

    def do_POST(self) -> None:
        pw = os.environ.get("APP_PASSWORD", "").strip()
        if len(pw) < 8 or not _same(self.headers.get("x-ultron-key", ""), pw):
            return self._fail(401, "Wrong app password.")
        try:
            size = min(int(self.headers.get("Content-Length") or 0), 20000)
            data = json.loads(self.rfile.read(size) or b"{}")
        except ValueError:
            return self._fail(400, "Bad request")
        text = re.sub(r"https?://\S+|[*_#`<>]", " ", str(data.get("text", "")))
        text = re.sub(r"\s+", " ", text).strip()[:1200]
        if not text:
            return self._fail(400, "Nothing to say")
        voice = data.get("voice") if data.get("voice") in VOICES else DEFAULT
        try:
            pitch = max(-40, min(10, int(data.get("pitch", -12))))
            rate = max(-30, min(40, int(data.get("rate", -6))))
        except (TypeError, ValueError):
            pitch, rate = -12, -6
        try:
            audio = asyncio.run(_synth(text, voice, pitch, rate))
        except Exception as exc:  # network / service hiccup: the phone falls back to its own voice
            return self._fail(502, f"Voice service unavailable ({type(exc).__name__})")
        if not audio:
            return self._fail(502, "Voice service returned no audio")
        self.send_response(200)
        self.send_header("Content-Type", "audio/mpeg")
        self.send_header("Content-Length", str(len(audio)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(audio)
