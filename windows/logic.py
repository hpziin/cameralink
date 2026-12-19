"""Lógica pura do CameraLink PC (sem rede e sem interface): endereços, SDP, composição de imagem, configurações."""
import json
import os
import re
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

LABEL_NAMES = {"front": "Frontal", "back": "Traseira", "main": "Câmera"}

SETTINGS_FILE = Path(os.environ.get("APPDATA", str(Path.home()))) / "CameraLink" / "settings.json"
DEFAULTS = {
    "server": "",
    "view": "split",
    "mirror": False,
    "vcam": False,
    "out_height": 720,   # 720 ou 1080 (16:9)
    "sound": True,
}


def load_settings():
    try:
        data = json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
    except Exception:
        data = {}
    return {**DEFAULTS, **{k: v for k, v in data.items() if k in DEFAULTS}}


def save_settings(cfg):
    try:
        SETTINGS_FILE.parent.mkdir(parents=True, exist_ok=True)
        SETTINGS_FILE.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    except Exception:
        pass


def parse_server(text):
    """'192.168.0.10:8080' -> ('http://192.168.0.10:8080', 'ws://192.168.0.10:8080').
    IP/localhost/.local usam http; domínios usam https. Retorna None se inválido."""
    s = (text or "").strip()
    if not s or re.fullmatch(r"https?:/*", s):
        return None
    s = s.rstrip("/")
    if "://" not in s:
        host = s.split("/")[0].split(":")[0]
        local = host == "localhost" or host.endswith(".local") or re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", host)
        s = ("http://" if local else "https://") + s
    m = re.match(r"^(https?)://([^/\s]+)", s)
    if not m:
        return None
    scheme, host = m.group(1), m.group(2)
    base = f"{scheme}://{host}"
    return base, ("wss://" if scheme == "https" else "ws://") + host


def parse_labels(sdp):
    """Mapeia cada mid de vídeo da oferta para o id de stream (a=msid) que o app Android define: front/back/main."""
    sections, cur = [], None
    for line in sdp.splitlines():
        line = line.strip()
        if line.startswith("m="):
            cur = {"kind": line[2:].split()[0], "mid": None, "stream": None}
            sections.append(cur)
        elif cur is not None and line.startswith("a=mid:"):
            cur["mid"] = line[6:]
        elif cur is not None and line.startswith("a=msid:") and cur["stream"] is None:
            cur["stream"] = line[7:].split()[0]
    return {s["mid"]: s["stream"] for s in sections if s["kind"] == "video" and s["mid"] is not None and s["stream"]}


def _font(size):
    try:
        return ImageFont.load_default(size=size)
    except Exception:
        return ImageFont.load_default()


def placeholder(w, h, text):
    img = Image.new("RGB", (w, h), (11, 13, 18))
    d = ImageDraw.Draw(img)
    f = _font(max(14, h // 22))
    box = d.textbbox((0, 0), text, font=f)
    d.text(((w - (box[2] - box[0])) // 2, (h - (box[3] - box[1])) // 2), text, fill=(139, 148, 168), font=f)
    return img


def fit(frame, w, h, mirror=False):
    """Encaixa um quadro (ndarray RGB) em w x h, com barras pretas, sem distorcer."""
    pil = Image.fromarray(frame)
    if mirror:
        pil = pil.transpose(Image.FLIP_LEFT_RIGHT)
    scale = min(w / pil.width, h / pil.height)
    nw, nh = max(1, int(pil.width * scale)), max(1, int(pil.height * scale))
    pil = pil.resize((nw, nh), Image.BILINEAR)
    canvas = Image.new("RGB", (w, h), (0, 0, 0))
    canvas.paste(pil, ((w - nw) // 2, (h - nh) // 2))
    return canvas


def compose(frames, view, w, h, mirror, empty_text):
    """Escolhe o que mostrar. frames: {'front'|'back'|'main': ndarray}. view: front | back | split."""
    if not frames:
        return placeholder(w, h, empty_text)
    if "main" in frames or len(frames) == 1:
        return fit(next(iter(frames.values())), w, h, mirror)
    if view == "split" and "front" in frames and "back" in frames:
        out = Image.new("RGB", (w, h), (0, 0, 0))
        half = w // 2
        out.paste(fit(frames["front"], half, h, mirror), (0, 0))
        out.paste(fit(frames["back"], w - half, h, False), (half, 0))
        return out
    pick = view if view in frames else next(iter(frames))
    return fit(frames[pick], w, h, mirror and pick == "front")
