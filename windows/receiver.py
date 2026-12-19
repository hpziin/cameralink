"""Receptor WebRTC do CameraLink PC: sinalização, vídeo, áudio e câmera virtual.

Roda em uma thread própria com asyncio; a interface só lê atributos e chama start()/stop().
"""
import asyncio
import json
import threading
import time
import urllib.request

import numpy as np
import websockets
from aiortc import RTCConfiguration, RTCIceServer, RTCPeerConnection, RTCSessionDescription
from aiortc.sdp import candidate_from_sdp

from logic import LABEL_NAMES, compose, parse_labels, parse_server

try:
    import pyvirtualcam
except Exception:  # pacote ausente: câmera virtual indisponível
    pyvirtualcam = None
try:
    import sounddevice
except Exception:
    sounddevice = None

ERRORS = {
    "invalid-code": "Código inválido ou expirado. Confira o código no app.",
    "too-many-attempts": "Muitas tentativas. Aguarde alguns minutos.",
    "room-full": "Esse celular já atingiu o limite de espectadores.",
}


class UserError(Exception):
    pass


def fetch_ice_servers(http_base):
    try:
        with urllib.request.urlopen(http_base + "/config", timeout=8) as r:
            cfg = json.loads(r.read().decode())
        servers = []
        for s in cfg.get("iceServers", []):
            servers.append(RTCIceServer(urls=s["urls"], username=s.get("username"), credential=s.get("credential")))
        if servers:
            return servers
    except Exception:
        pass
    return [RTCIceServer(urls="stun:stun.l.google.com:19302")]


class Receiver:
    def __init__(self, cfg):
        # ---- lidos pela interface
        self.state = ("idle", "Desconectado")     # (idle|connecting|waiting|live|error, texto)
        self.output = None                        # PIL.Image mais recente (o que vai para a câmera virtual)
        self.out_ver = 0
        self.stats = ""
        self.labels = set()                       # câmeras recebidas: front/back/main
        self.vcam_msg = ""
        # ---- ajustes (a interface escreve, o loop lê)
        self.view = cfg.get("view", "split")
        self.mirror = bool(cfg.get("mirror"))
        self.want_vcam = bool(cfg.get("vcam"))
        self.out_h = int(cfg.get("out_height", 720))
        self.sound = bool(cfg.get("sound", True))
        # ---- internos
        self._frames = {}
        self._counts = {}
        self._sizes = {}
        self._pc = None
        self._ws = None
        self._pending = []
        self._consumers = []
        self._audio_stream = None
        self._future = None
        self.loop = asyncio.new_event_loop()
        threading.Thread(target=self._run_loop, daemon=True).start()
        asyncio.run_coroutine_threadsafe(self._pump(), self.loop)

    def _run_loop(self):
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()

    # ------------------------------------------------------------------ API para a interface
    def start(self, server, code):
        self.stop()
        self._future = asyncio.run_coroutine_threadsafe(self._session(server, code), self.loop)

    def stop(self):
        f, self._future = self._future, None
        if f is not None:
            f.cancel()
        self.state = ("idle", "Desconectado")

    def shutdown(self):
        self.stop()
        self.want_vcam = False
        time.sleep(0.2)

    # ------------------------------------------------------------------ sessão
    async def _session(self, server, code):
        addr = parse_server(server)
        self.state = ("connecting", "Conectando ao servidor…")
        try:
            ice = await self.loop.run_in_executor(None, fetch_ice_servers, addr[0])
            self._ice = ice
            async with websockets.connect(addr[1], max_size=2 ** 20) as ws:
                self._ws = ws
                await ws.send(json.dumps({"type": "join", "code": code}))
                async for raw in ws:
                    await self._on_message(json.loads(raw))
            raise UserError("A conexão com o servidor foi encerrada.")
        except asyncio.CancelledError:
            raise
        except UserError as e:
            self.state = ("error", str(e))
        except Exception as e:
            self.state = ("error", f"Falha na conexão: {e}")
        finally:
            await self._close_peer()
            if self._ws is not None:
                try:
                    await self._ws.send(json.dumps({"type": "leave"}))
                    await self._ws.close()
                except Exception:
                    pass
            self._ws = None

    async def _on_message(self, msg):
        t = msg.get("type")
        if t == "waiting":
            self.state = ("waiting", "Aguardando autorização no celular…")
        elif t == "joined":
            self.state = ("connecting", "Conectando o vídeo…")
        elif t == "denied":
            raise UserError("O celular negou a conexão.")
        elif t == "ended":
            raise UserError("O celular encerrou a transmissão.")
        elif t == "error":
            raise UserError(ERRORS.get(msg.get("error"), "Erro de conexão."))
        elif t == "signal":
            await self._on_signal(msg.get("data") or {})

    async def _send_signal(self, data):
        if self._ws is not None:
            await self._ws.send(json.dumps({"type": "signal", "data": data}))

    # ------------------------------------------------------------------ WebRTC
    async def _close_peer(self):
        for task in self._consumers:
            task.cancel()
        self._consumers = []
        pc, self._pc = self._pc, None
        if pc is not None:
            try:
                await pc.close()
            except Exception:
                pass
        if self._audio_stream is not None:
            try:
                self._audio_stream.close()
            except Exception:
                pass
            self._audio_stream = None
        self._frames = {}
        self._counts = {}
        self._sizes = {}
        self._pending = []
        self.labels = set()
        self.stats = ""

    async def _on_signal(self, data):
        kind = data.get("kind")
        if kind == "reset":
            await self._close_peer()
        elif kind == "offer":
            await self._close_peer()
            pc = RTCPeerConnection(RTCConfiguration(iceServers=self._ice))
            self._pc = pc

            @pc.on("connectionstatechange")
            async def _changed():
                if pc.connectionState == "failed":
                    self.state = ("error", "Falha na conexão de vídeo. Em redes diferentes, o servidor precisa de TURN.")

            sdp = data["sdp"]
            labels = parse_labels(sdp)
            await pc.setRemoteDescription(RTCSessionDescription(sdp=sdp, type="offer"))
            for c in self._pending:
                await self._add_candidate(c)
            self._pending = []
            await pc.setLocalDescription(await pc.createAnswer())
            await self._send_signal({"kind": "answer", "sdp": pc.localDescription.sdp})
            for tr in pc.getTransceivers():
                track = tr.receiver.track
                if track is None:
                    continue
                if track.kind == "video":
                    label = labels.get(tr.mid, "main")
                    self._consumers.append(asyncio.ensure_future(self._consume_video(label, track)))
                else:
                    self._consumers.append(asyncio.ensure_future(self._consume_audio(track)))
        elif kind == "candidate":
            if self._pc is None or self._pc.remoteDescription is None:
                self._pending.append(data)
            else:
                await self._add_candidate(data)

    async def _add_candidate(self, data):
        text = (data.get("candidate") or "").strip()
        if not text:
            return
        try:
            cand = candidate_from_sdp(text.split(":", 1)[1] if text.startswith("candidate:") else text)
            cand.sdpMid = data.get("sdpMid")
            cand.sdpMLineIndex = data.get("sdpMLineIndex")
            await self._pc.addIceCandidate(cand)
        except Exception:
            pass

    async def _consume_video(self, label, track):
        try:
            while True:
                frame = await track.recv()
                img = frame.to_ndarray(format="rgb24")
                self._frames[label] = img
                self._counts[label] = self._counts.get(label, 0) + 1
                self._sizes[label] = img.shape[:2]
                if label not in self.labels:
                    self.labels = self.labels | {label}
                if self.state[0] != "live":
                    self.state = ("live", "Ao vivo")
        except asyncio.CancelledError:
            raise
        except Exception:
            pass

    async def _consume_audio(self, track):
        try:
            while True:
                frame = await track.recv()          # sempre drena, mesmo mudo
                if not (self.sound and sounddevice is not None):
                    continue
                if self._audio_stream is None:
                    self._audio_stream = sounddevice.RawOutputStream(
                        samplerate=frame.sample_rate, channels=len(frame.layout.channels), dtype="int16", latency="low"
                    )
                    self._audio_stream.start()
                data = frame.to_ndarray().astype(np.int16).tobytes()
                await self.loop.run_in_executor(None, self._audio_stream.write, data)
        except asyncio.CancelledError:
            raise
        except Exception:
            pass

    # ------------------------------------------------------------------ composição + câmera virtual
    async def _pump(self):
        vcam, vsize, last_stat = None, None, time.time()
        while True:
            t0 = time.perf_counter()
            h = self.out_h
            w = h * 16 // 9
            wait = "Aguardando vídeo…" if self.state[0] != "idle" else "CameraLink"
            frame = compose(dict(self._frames), self.view, w, h, self.mirror, wait)
            self.output = frame
            self.out_ver += 1

            if self.want_vcam and (vcam is None or vsize != (w, h)):
                if vcam is not None:
                    vcam.close()
                    vcam = None
                try:
                    if pyvirtualcam is None:
                        raise RuntimeError("pacote pyvirtualcam ausente")
                    vcam = pyvirtualcam.Camera(width=w, height=h, fps=30, fmt=pyvirtualcam.PixelFormat.RGB)
                    vsize = (w, h)
                    self.vcam_msg = f"Câmera virtual ligada: {vcam.device}"
                except Exception as e:
                    vcam = None
                    self.want_vcam = False
                    self.vcam_msg = f"Câmera virtual indisponível ({e}). Instale o OBS Studio e tente de novo."
            elif not self.want_vcam and vcam is not None:
                vcam.close()
                vcam = None
                self.vcam_msg = ""
            if vcam is not None:
                try:
                    vcam.send(np.asarray(frame))
                except Exception as e:
                    vcam = None
                    self.want_vcam = False
                    self.vcam_msg = f"Erro na câmera virtual: {e}"

            now = time.time()
            if now - last_stat >= 1.0:
                parts = []
                for label, n in sorted(self._counts.items()):
                    hh, ww = self._sizes.get(label, (0, 0))
                    parts.append(f"{LABEL_NAMES.get(label, label)} {hh}p · {round(n / (now - last_stat))} fps")
                self._counts = {k: 0 for k in self._counts}
                self.stats = "   |   ".join(parts)
                last_stat = now
            await asyncio.sleep(max(0.0, 1 / 30 - (time.perf_counter() - t0)))
