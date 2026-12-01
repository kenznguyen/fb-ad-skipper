"""scrcpy bot — ứng dụng GUI (tkinter, dùng stdlib, không thêm dependency).

Launcher thao tác cho bot scrcpy qua scrcpy: chọn target, cấu hình, start/stop,
xem log. Logic bot nằm ở `python -m stealth_bot`; app chỉ gửi lệnh và đọc log.
"""

from __future__ import annotations

import os
import queue
import subprocess
import sys
import threading
from tkinter import Tk, BooleanVar, Button, Checkbutton, Combobox, Entry, Scrollbar, StringVar, Text
from tkinter import ttk

BOT_DIR = os.path.dirname(os.path.abspath(__file__))


class ScrcpyBotApp(tk.Tk):
    def __init__(self) -> None:
        super().__init__()
        self.title("scrcpy bot")
        self.geometry("560x460")

        self.proc = None
        self.log_queue: "queue.Queue" = queue.Queue()

        ttk.Label(self, text="Target:").grid(row=0, column=0, sticky="w", padx=5, pady=5)
        self.target_var = StringVar(value="flickjoy")
        ttk.Combobox(
            self,
            textvariable=self.target_var,
            values=("flickjoy", "storyblast"),
            state="readonly",
        ).grid(row=0, column=1, sticky="w", padx=5, pady=5)

        ttk.Label(self, text="Serial:").grid(row=1, column=0, sticky="w", padx=5, pady=5)
        self.serial_var = StringVar(value="")
        ttk.Entry(self, textvariable=self.serial_var, width=24).grid(row=1, column=1, sticky="w", padx=5, pady=5)

        ttk.Label(self, text="Duration (s):").grid(row=2, column=0, sticky="w", padx=5, pady=5)
        self.duration_var = StringVar(value="600")
        ttk.Entry(self, textvariable=self.duration_var, width=10).grid(row=2, column=1, sticky="w", padx=5, pady=5)

        self.dry_var = BooleanVar(value=False)
        self.debug_var = BooleanVar(value=False)
        ttk.Checkbutton(self, text="Dry-run (chỉ log)", variable=self.dry_var).grid(row=3, column=0, sticky="w", padx=5, pady=5)
        ttk.Checkbutton(self, text="Debug", variable=self.debug_var).grid(row=3, column=1, sticky="w", padx=5, pady=5)

        btn_frame = ttk.Frame(self)
        btn_frame.grid(row=4, column=0, columnspan=2, pady=8, sticky="w")
        ttk.Button(btn_frame, text="Start", command=self.start).grid(row=0, column=0, padx=5)
        ttk.Button(btn_frame, text="Stop", command=self.stop).grid(row=0, column=1, padx=5)

        self.log = Text(self, height=16, width=78)
        self.log.grid(row=5, column=0, columnspan=2, sticky="nsew", padx=5, pady=5)
        scroll = Scrollbar(self, command=self.log.yview)
        self.log.configure(yscrollcommand=scroll.set)
        self.grid_rowconfigure(5, weight=1)
        self.grid_columnconfigure(1, weight=1)

        self.protocol("WM_DELETE_WINDOW", self.destroy)
        self.after(100, self._pump)

    def start(self) -> None:
        if self.proc is not None and self.proc.poll() is None:
            return
        args = [sys.executable, "-m", "stealth_bot", "--target", self.target_var.get()]
        serial = self.serial_var.get().strip()
        if serial:
            args += ["--serial", serial]
        args += ["--duration", self.duration_var.get().strip() or "600"]
        if self.dry_var.get():
            args.append("--dry-run")
        if self.debug_var.get():
            args.append("--debug")
        self.proc = subprocess.Popen(
            args,
            cwd=BOT_DIR,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
        )
        threading.Thread(target=self._reader, daemon=True).start()
        self._pump()

    def stop(self) -> None:
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()

    def _reader(self, proc: "subprocess.Popen") -> None:
        assert proc.stdout is not None
        for raw in proc.stdout:
            self.log_queue.put(raw.rstrip("\n"))
        self.log_queue.put(None)

    def _pump(self) -> None:
        while True:
            try:
                line = self.log_queue.get_nowait()
            except queue.Empty:
                break
            if line is None:
                break
            self.log.insert("end", f"{line}\n")
            self.log.see("end")
        if self.proc is not None and self.proc.poll() is not None:
            self.log.insert("end", f"[scrcpy-app] bot kết thúc (exit={self.proc.returncode})\n")
            self.proc = None
            return
        self.after(100, self._pump)


def main() -> None:
    ScrcpyBotApp().mainloop()


if __name__ == "__main__":
    main()
