"""CameraLink PC — receptor para Windows com câmera virtual (aparece no app Câmera do Windows)."""
import re
import tkinter as tk

from PIL import Image, ImageTk

from logic import load_settings, parse_server, save_settings
from receiver import Receiver

BG, PANEL, LINE, TEXT, MUTED = "#0b0d12", "#151922", "#2a3142", "#eef1f8", "#8b94a8"
BLUE, GREEN, AMBER, RED = "#2f7bff", "#2ee59d", "#ffb02e", "#ff4d5e"
STATE_COLOR = {"idle": MUTED, "connecting": AMBER, "waiting": AMBER, "live": GREEN, "error": RED}


def button(parent, text, command, kind="ghost", **kw):
    colors = {"primary": (BLUE, "#ffffff"), "ghost": (PANEL, TEXT), "danger": ("#3a1820", "#ff8b97")}
    bg, fg = colors[kind]
    return tk.Button(
        parent, text=text, command=command, bg=bg, fg=fg, activebackground=BLUE if kind != "danger" else RED,
        activeforeground="#ffffff", relief="flat", bd=0, padx=16, pady=8, cursor="hand2",
        font=("Segoe UI", 10, "bold"), highlightthickness=1, highlightbackground=LINE, **kw,
    )


class App:
    def __init__(self):
        try:  # nitidez em telas de alta resolução
            import ctypes
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            pass
        self.cfg = load_settings()
        self.rx = Receiver(self.cfg)
        self.root = tk.Tk()
        self.root.title("CameraLink")
        self.root.geometry("1100x680")
        self.root.minsize(760, 480)
        self.root.configure(bg=BG)
        self.screen = "connect"
        self.clean = False
        self.always_top = False
        self.photo = None
        self.last_ver = -1
        self.last_size = None
        self._drag = (0, 0)

        self.vars = {
            "view": tk.StringVar(value=self.cfg["view"]),
            "mirror": tk.BooleanVar(value=self.cfg["mirror"]),
            "vcam": tk.BooleanVar(value=self.cfg["vcam"]),
            "sound": tk.BooleanVar(value=self.cfg["sound"]),
            "res": tk.StringVar(value=f'{self.cfg["out_height"]}p'),
        }
        self._build_connect()
        self._build_viewer()
        self._show("connect")

        self.root.bind("<Escape>", lambda e: self.toggle_clean() if self.clean else None)
        self.root.bind("<F11>", lambda e: self.toggle_clean())
        self.root.bind("<Control-h>", lambda e: self.toggle_clean())
        self.root.protocol("WM_DELETE_WINDOW", self.quit)
        self.root.after(33, self._tick)

    # ------------------------------------------------------------------ telas
    def _build_connect(self):
        f = self.connect_frame = tk.Frame(self.root, bg=BG)
        card = tk.Frame(f, bg=PANEL, highlightthickness=1, highlightbackground=LINE, padx=36, pady=30)
        card.place(relx=0.5, rely=0.5, anchor="center")
        tk.Label(card, text="Camera", bg=PANEL, fg=TEXT, font=("Segoe UI", 28, "bold")).grid(row=0, column=0, sticky="e")
        tk.Label(card, text="Link", bg=PANEL, fg=BLUE, font=("Segoe UI", 28, "bold")).grid(row=0, column=1, sticky="w")
        tk.Label(card, text="Receba a câmera do celular e use como webcam no Windows.", bg=PANEL, fg=MUTED,
                 font=("Segoe UI", 10)).grid(row=1, column=0, columnspan=2, pady=(0, 18))

        tk.Label(card, text="Endereço do servidor", bg=PANEL, fg=MUTED, anchor="w").grid(row=2, column=0, columnspan=2, sticky="we")
        self.e_server = tk.Entry(card, bg=BG, fg=TEXT, insertbackground=TEXT, relief="flat", font=("Segoe UI", 13),
                                 highlightthickness=1, highlightbackground=LINE, highlightcolor=BLUE, width=30)
        self.e_server.grid(row=3, column=0, columnspan=2, sticky="we", ipady=8, pady=(2, 12))
        self.e_server.insert(0, self.cfg["server"] or "localhost:8080")

        tk.Label(card, text="Código de conexão", bg=PANEL, fg=MUTED, anchor="w").grid(row=4, column=0, columnspan=2, sticky="we")
        self.e_code = tk.Entry(card, bg=BG, fg=BLUE, insertbackground=TEXT, relief="flat", justify="center",
                               font=("Consolas", 26, "bold"), highlightthickness=1, highlightbackground=LINE,
                               highlightcolor=BLUE, width=10)
        self.e_code.grid(row=5, column=0, columnspan=2, sticky="we", ipady=6, pady=(2, 14))
        self.e_code.bind("<Return>", lambda e: self.connect())
        self.e_server.bind("<Return>", lambda e: self.e_code.focus_set())
        self.e_code.focus_set()

        button(card, "Conectar dispositivo", self.connect, "primary").grid(row=6, column=0, columnspan=2, sticky="we")
        self.lbl_error = tk.Label(card, text="", bg=PANEL, fg="#ff8b97", wraplength=380, justify="left")
        self.lbl_error.grid(row=7, column=0, columnspan=2, pady=(10, 0))

    def _build_viewer(self):
        f = self.viewer_frame = tk.Frame(self.root, bg="#000000")
        self.top = tk.Frame(f, bg=PANEL)
        self.top.pack(side="top", fill="x")
        self.dot = tk.Label(self.top, text="●", bg=PANEL, fg=AMBER, font=("Segoe UI", 12))
        self.dot.pack(side="left", padx=(14, 4), pady=8)
        self.lbl_status = tk.Label(self.top, text="", bg=PANEL, fg=TEXT, font=("Segoe UI", 10, "bold"))
        self.lbl_status.pack(side="left")
        self.lbl_stats = tk.Label(self.top, text="", bg=PANEL, fg=MUTED, font=("Segoe UI", 9))
        self.lbl_stats.pack(side="left", padx=18)

        self.canvas = tk.Canvas(f, bg="#000000", highlightthickness=0)
        self.canvas.pack(side="top", fill="both", expand=True)
        for w in (self.canvas,):
            w.bind("<Double-Button-1>", lambda e: self.toggle_clean())
            w.bind("<ButtonPress-1>", self._drag_start)
            w.bind("<B1-Motion>", self._drag_move)
            w.bind("<Button-3>", self._menu)

        self.bar = tk.Frame(f, bg=PANEL)
        self.bar.pack(side="bottom", fill="x")
        inner = tk.Frame(self.bar, bg=PANEL)
        inner.pack(fill="x", padx=12, pady=10)

        # escolha da câmera exibida/enviada à câmera virtual
        tk.Label(inner, text="Câmera:", bg=PANEL, fg=MUTED).pack(side="left", padx=(0, 6))
        self.view_buttons = []
        for text, value in (("Frontal", "front"), ("Traseira", "back"), ("Dividido", "split")):
            rb = tk.Radiobutton(
                inner, text=text, value=value, variable=self.vars["view"], command=self._apply, indicatoron=0,
                bg=PANEL, fg=TEXT, selectcolor=BLUE, activebackground=BLUE, activeforeground="#fff", relief="flat",
                padx=14, pady=7, bd=0, highlightthickness=1, highlightbackground=LINE, cursor="hand2",
                font=("Segoe UI", 10, "bold"),
            )
            rb.pack(side="left", padx=2)
            self.view_buttons.append(rb)
        self.lbl_single = tk.Label(inner, text="", bg=PANEL, fg=MUTED, font=("Segoe UI", 9))
        self.lbl_single.pack(side="left", padx=8)

        def check(text, key):
            return tk.Checkbutton(inner, text=text, variable=self.vars[key], command=self._apply, bg=PANEL, fg=TEXT,
                                  selectcolor=BG, activebackground=PANEL, activeforeground=TEXT, cursor="hand2")

        check("Espelhar", "mirror").pack(side="left", padx=(14, 4))
        check("Som", "sound").pack(side="left", padx=4)
        check("Câmera virtual", "vcam").pack(side="left", padx=4)
        om = tk.OptionMenu(inner, self.vars["res"], "720p", "1080p", command=lambda _=None: self._apply())
        om.configure(bg=PANEL, fg=TEXT, activebackground=BLUE, relief="flat", highlightthickness=1,
                     highlightbackground=LINE, bd=0)
        om["menu"].configure(bg=PANEL, fg=TEXT)
        om.pack(side="left", padx=6)

        button(inner, "Desconectar", self.disconnect, "danger").pack(side="right")
        button(inner, "Ocultar interface", self.toggle_clean).pack(side="right", padx=8)
        self.lbl_vcam = tk.Label(self.bar, text="", bg=PANEL, fg=MUTED, anchor="w", font=("Segoe UI", 9))
        self.lbl_vcam.pack(fill="x", padx=14, pady=(0, 8))

    def _show(self, name):
        self.screen = name
        self.connect_frame.pack_forget()
        self.viewer_frame.pack_forget()
        (self.connect_frame if name == "connect" else self.viewer_frame).pack(fill="both", expand=True)

    # ------------------------------------------------------------------ ações
    def connect(self):
        server, code = self.e_server.get().strip(), re.sub(r"\D", "", self.e_code.get())
        if parse_server(server) is None:
            return self._error("Digite o endereço do servidor, por exemplo 192.168.0.10:8080")
        if len(code) != 6:
            return self._error("Digite o código de 6 dígitos exibido no app do celular.")
        self.lbl_error.config(text="")
        self.cfg["server"] = server
        self._apply()
        self.rx.start(server, code)
        self._show("viewer")

    def _error(self, text):
        self.lbl_error.config(text=text)

    def disconnect(self):
        self.rx.stop()
        if self.clean:
            self.toggle_clean()
        self._show("connect")

    def _apply(self):
        v = self.vars
        self.rx.view = v["view"].get()
        self.rx.mirror = v["mirror"].get()
        self.rx.sound = v["sound"].get()
        self.rx.out_h = 1080 if v["res"].get() == "1080p" else 720
        self.rx.want_vcam = v["vcam"].get()
        self.cfg.update(view=self.rx.view, mirror=self.rx.mirror, sound=self.rx.sound,
                        out_height=self.rx.out_h, vcam=self.rx.want_vcam)
        save_settings(self.cfg)

    def quit(self):
        self._apply()
        self.rx.shutdown()
        self.root.destroy()

    # ------------------------------------------------------------------ modo "só a câmera"
    def toggle_clean(self):
        if self.screen != "viewer":
            return
        self.clean = not self.clean
        self.root.withdraw()
        if self.clean:
            self.top.pack_forget()
            self.bar.pack_forget()
            self.root.overrideredirect(True)      # sem barra de título nem bordas
        else:
            self.root.overrideredirect(False)
            self.bar.pack(side="bottom", fill="x", before=self.canvas)
            self.top.pack(side="top", fill="x", before=self.canvas)
        self.root.deiconify()
        self.last_size = None

    def _drag_start(self, e):
        self._drag = (e.x_root - self.root.winfo_x(), e.y_root - self.root.winfo_y())

    def _drag_move(self, e):
        if self.clean:
            self.root.geometry(f"+{e.x_root - self._drag[0]}+{e.y_root - self._drag[1]}")

    def _menu(self, e):
        m = tk.Menu(self.root, tearoff=0, bg=PANEL, fg=TEXT, activebackground=BLUE)
        m.add_command(label="Mostrar interface" if self.clean else "Ocultar interface", command=self.toggle_clean)
        m.add_command(label="Sempre no topo: " + ("desligar" if self.always_top else "ligar"), command=self._toggle_top)
        for label, value in (("Câmera frontal", "front"), ("Câmera traseira", "back"), ("Dividido", "split")):
            m.add_command(label=label, command=lambda v=value: (self.vars["view"].set(v), self._apply()))
        m.add_separator()
        m.add_command(label="Desconectar", command=self.disconnect)
        m.tk_popup(e.x_root, e.y_root)

    def _toggle_top(self):
        self.always_top = not self.always_top
        self.root.attributes("-topmost", self.always_top)

    # ------------------------------------------------------------------ atualização periódica
    def _tick(self):
        try:
            self._update()
        finally:
            self.root.after(33, self._tick)

    def _update(self):
        kind, text = self.rx.state
        if self.screen == "viewer" and kind == "error":
            self.rx.stop()
            if self.clean:
                self.toggle_clean()
            self._show("connect")
            self._error(text)
            return
        if self.screen != "viewer":
            return

        self.dot.config(fg=STATE_COLOR.get(kind, MUTED))
        self.lbl_status.config(text=text)
        self.lbl_stats.config(text=self.rx.stats)
        self.lbl_vcam.config(text=self.rx.vcam_msg or "Dica: ative \"Câmera virtual\" e escolha \"OBS Virtual Camera\" no app Câmera do Windows.")
        if self.vars["vcam"].get() != self.rx.want_vcam:       # o receptor desligou (ex.: OBS ausente)
            self.vars["vcam"].set(self.rx.want_vcam)

        both = {"front", "back"} <= self.rx.labels
        for rb in self.view_buttons:
            rb.config(state="normal" if both else "disabled")
        self.lbl_single.config(text="" if both else ("câmera única" if self.rx.labels else ""))

        img = self.rx.output
        cw, ch = self.canvas.winfo_width(), self.canvas.winfo_height()
        if img is None or cw < 2 or ch < 2:
            return
        if self.rx.out_ver == self.last_ver and (cw, ch) == self.last_size:
            return
        self.last_ver, self.last_size = self.rx.out_ver, (cw, ch)
        scale = min(cw / img.width, ch / img.height)
        shown = img.resize((max(1, int(img.width * scale)), max(1, int(img.height * scale))), Image.BILINEAR)
        self.photo = ImageTk.PhotoImage(shown)
        self.canvas.delete("all")
        self.canvas.create_image(cw // 2, ch // 2, image=self.photo)

    def run(self):
        self.root.mainloop()


if __name__ == "__main__":
    App().run()
