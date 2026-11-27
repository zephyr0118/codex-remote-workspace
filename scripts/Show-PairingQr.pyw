import argparse
import ipaddress
import json
import os
import re
from pathlib import Path
from urllib.parse import urlsplit


QR_PREFIX = "codex-remote-pairing:"
CODEX_PACKAGE_FAMILY = "OpenAI.Codex_2p2nqsd0c76g0"
LAN_NETWORKS = tuple(ipaddress.IPv4Network(network) for network in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10",
))


def pairing_file(local_app_data):
    relative = Path("CodexRemotePairing") / "pairing-phone.json"
    default = local_app_data / relative
    if default.is_file():
        return default

    # Codex's packaged processes may write through to this cache. Explorer
    # opens the same LocalAppData path without the package's redirection.
    packaged = local_app_data / "Packages" / CODEX_PACKAGE_FAMILY / "LocalCache" / "Local" / relative
    if packaged.is_file():
        return packaged
    raise FileNotFoundError("Phone pairing file is missing")


def is_lan_host(host):
    try:
        address = ipaddress.IPv4Address(host)
    except ipaddress.AddressValueError:
        return len(host) <= 253 and re.fullmatch(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+local", host) is not None
    return str(address) == host and any(address in network for network in LAN_NETWORKS)


def pairing_payload(path, allow_preview=False):
    stored = json.loads(path.read_text(encoding="utf-8-sig"))
    details = {name: stored[name] for name in ("url", "token", "key")}
    address = urlsplit(details["url"])
    local_preview = allow_preview and address.scheme == "ws" and address.hostname in ("127.0.0.1", "localhost")
    local_lan = address.scheme == "ws" and stored.get("lanMode") is True and address.hostname and is_lan_host(address.hostname)
    if (address.scheme != "wss" and not local_preview and not local_lan) or not address.hostname or address.username is not None or address.query or address.fragment:
        raise ValueError("Invalid pairing endpoint")
    if local_lan:
        details["lanMode"] = True
    fallback = stored.get("fallbackUrl")
    if fallback:
        secondary = urlsplit(fallback)
        if (not local_lan or secondary.scheme != "wss" or not secondary.hostname or secondary.username is not None
                or secondary.query or secondary.fragment or secondary.path not in ("", "/", "/v1/phone")):
            raise ValueError("Invalid fallback endpoint")
        details["fallbackUrl"] = fallback
    name = stored.get("name")
    if isinstance(name, str) and name.strip():
        details["name"] = name.strip()[:64]
    return QR_PREFIX + json.dumps(details, separators=(",", ":")), f"{address.scheme}://{address.netloc}"


def qr_image(payload):
    import cv2
    from PIL import Image

    params = cv2.QRCodeEncoder_Params()
    params.correction_level = cv2.QRCodeEncoder_CORRECT_LEVEL_M
    matrix = cv2.QRCodeEncoder_create(params).encode(payload)
    matrix = cv2.copyMakeBorder(matrix, 3, 3, 3, 3, cv2.BORDER_CONSTANT, value=255)
    size = matrix.shape[0] * max(5, 340 // matrix.shape[0])
    return Image.fromarray(matrix).resize((size, size), Image.Resampling.NEAREST)


def main():
    import tkinter as tk
    from tkinter import messagebox

    parser = argparse.ArgumentParser()
    parser.add_argument("--preview-file", type=Path)
    parser.add_argument("--pairing-file", type=Path)
    args = parser.parse_args()
    preview = args.preview_file
    window = tk.Tk()
    window.withdraw()
    try:
        path = preview or args.pairing_file or pairing_file(Path(os.environ["LOCALAPPDATA"]))
        payload, endpoint = pairing_payload(path, allow_preview=preview is not None)
    except FileNotFoundError:
        messagebox.showerror("手机扫码配对", "找不到本机的手机配对资料。", parent=window)
        window.destroy()
        return
    except (OSError, ValueError, KeyError, TypeError):
        messagebox.showerror("手机扫码配对", "手机配对资料无法读取，请检查中转地址和配对参数。", parent=window)
        window.destroy()
        return

    try:
        from PIL import ImageTk

        image = ImageTk.PhotoImage(qr_image(payload), master=window)
    except Exception:
        messagebox.showerror("手机扫码配对", "无法绘制配对码，请检查本机扫码组件。", parent=window)
        window.destroy()
        return

    background = "#151922"
    window.title("远程工作台 · 手机配对")
    window.configure(background=background)
    window.resizable(False, False)
    panel = tk.Frame(window, background=background, padx=38, pady=28)
    panel.pack()
    tk.Label(panel, text="手机扫码配对", font=("Microsoft YaHei UI", 18, "bold"),
             foreground="#f7f8fb", background=background).pack()
    instruction = "在「远程工作台预览」中选「连接电脑 → 扫码连接」" if preview else "在安卓远程工作台中选「连接 → 扫码连接」"
    tk.Label(panel, text=instruction,
             font=("Microsoft YaHei UI", 10), foreground="#d1d6e1",
             background=background).pack(pady=(8, 16))
    tk.Label(panel, image=image, borderwidth=0, background="#ffffff").pack()
    tk.Label(panel, text=endpoint, font=("Consolas", 11),
             foreground="#c2d4f5", background=background).pack(pady=(14, 0))
    tk.Label(panel, text="配对码含连接凭据，请仅供自己的手机使用。",
             font=("Microsoft YaHei UI", 9), foreground="#adb6c8",
             background=background).pack(pady=(7, 0))
    window.bind("<Escape>", lambda event: window.destroy())
    window.deiconify()
    window.mainloop()


if __name__ == "__main__":
    main()
