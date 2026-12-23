import re
import io
import os
import sys
import json
import time
import shutil
import socket
import struct
import platform
import threading
import http.client
import urllib.parse
import urllib.request
import subprocess
from datetime import datetime
from http.server import HTTPServer, BaseHTTPRequestHandler
from socketserver import ThreadingMixIn

from PyQt5.QtCore import Qt, QObject, pyqtSignal as Signal, QUrl, QTimer
from PyQt5.QtGui import QPixmap, QDesktopServices, QFont, QIcon
from PyQt5.QtWidgets import (
    QApplication, QMainWindow, QWidget, QVBoxLayout, QHBoxLayout,
    QLabel, QPushButton, QFileDialog, QTextEdit, QFrame, QLineEdit,
    QMessageBox, QInputDialog, QScrollArea, QProgressBar
)
from PyQt5.QtCore import Qt, QTimer
from PyQt5.QtWidgets import QWidget, QLineEdit
import zipfile
import tempfile

try:
    import qrcode
    HAS_QR = True
except ImportError:
    HAS_QR = False

PORT = 8000
PC_BUILD = 5
GITHUB_REPO = "saidnassr/local_share_android"
DISCOVERY_PORT = 45454
if getattr(sys, "frozen", False):
    BASE_DIR = os.path.dirname(sys.executable)
    RESOURCE_DIR = getattr(sys, "_MEIPASS", BASE_DIR)
else:
    BASE_DIR = os.path.dirname(os.path.abspath(__file__))
    RESOURCE_DIR = BASE_DIR
DEFAULT_SHARED_DIR = os.path.join(BASE_DIR, "Shared_Files")
CONFIG_PATH = os.path.join(BASE_DIR, "config.json")
ICON_PATH = os.path.join(RESOURCE_DIR, "local_share.svg")
SELF_ID = f"pc_{socket.gethostname()}"
os.makedirs(DEFAULT_SHARED_DIR, exist_ok=True)


def load_config():
    if os.path.exists(CONFIG_PATH):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                cfg = json.load(f)
                cfg.setdefault("trusted_devices", {})
                return cfg
        except Exception:
            pass
    return {
        "device_name": socket.gethostname(),
        "shared_dir": DEFAULT_SHARED_DIR,
        "pin": "",
        "trusted_devices": {}
    }


def save_config(cfg):
    try:
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(cfg, f, ensure_ascii=False, indent=2)
    except Exception:
        pass


def get_local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
    except Exception:
        try:
            ip = socket.gethostbyname(socket.gethostname())
        except Exception:
            ip = "127.0.0.1"
    finally:
        s.close()
    return ip


def format_size(size_bytes):
    try:
        size_bytes = float(size_bytes)
    except Exception:
        return "0 B"
    for unit in ["B", "KB", "MB", "GB", "TB"]:
        if size_bytes < 1024:
            return f"{size_bytes:.1f} {unit}" if unit != "B" else f"{int(size_bytes)} B"
        size_bytes /= 1024
    return f"{size_bytes:.1f} PB"


def get_unique_path(directory, filename):
    safe_name = os.path.basename(filename).strip()
    if not safe_name or safe_name in (".", ".."):
        safe_name = "unnamed_file"
    name, ext = os.path.splitext(safe_name)
    candidate = safe_name
    counter = 1
    while os.path.exists(os.path.join(directory, candidate)):
        candidate = f"{name} ({counter}){ext}"
        counter += 1
    return os.path.join(directory, candidate), candidate


def start_udp_broadcast(stop_event, get_name, get_pin):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    while not stop_event.is_set():
        payload = json.dumps({
            "id": SELF_ID,
            "name": get_name(),
            "os": platform.system(),
            "port": PORT,
            "pin_required": bool(get_pin())
        }, ensure_ascii=False).encode("utf-8")
        try:
            sock.sendto(payload, ("255.255.255.255", DISCOVERY_PORT))
        except Exception:
            pass
        stop_event.wait(2)
    sock.close()


def start_udp_listener(stop_event, peers_dict, peers_lock, signals):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if hasattr(socket, "SO_REUSEPORT"):
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
        except Exception:
            pass
    try:
        sock.bind(("", DISCOVERY_PORT))
    except Exception:
        sock.close()
        return
    sock.settimeout(1.5)
    while not stop_event.is_set():
        try:
            data, addr = sock.recvfrom(2048)
            info = json.loads(data.decode("utf-8", errors="ignore"))
            pid = info.get("id", "")
            if not pid or pid == SELF_ID:
                continue
            with peers_lock:
                peers_dict[pid] = {
                    "id": pid,
                    "name": info.get("name", "Android"),
                    "os": info.get("os", "Android"),
                    "ip": addr[0],
                    "port": int(info.get("port", 8080)),
                    "pin_required": bool(info.get("pin_required", False)),
                    "last_seen": time.time()
                }
            signals.peers_changed.emit()
        except socket.timeout:
            continue
        except Exception:
            continue
    sock.close()


HTML_PAGE = """<!DOCTYPE html>
<html lang="ar" dir="rtl">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>نقل الملفات المحلي</title>
<style>
  * { box-sizing: border-box; font-family: system-ui, -apple-system, sans-serif; }
  body { background: #0f172a; color: #f8fafc; margin: 0; padding: 16px; }
  .container { max-width: 680px; margin: 0 auto; }
  h1 { text-align: center; font-size: 1.4rem; margin-bottom: 18px; color: #38bdf8; }
  .card { background: #1e293b; border: 1px solid #334155; border-radius: 14px; padding: 18px; margin-bottom: 16px; }
  .card h2 { margin: 0 0 12px; font-size: 1.05rem; color: #e2e8f0; }
  .upload-box { border: 2px dashed #38bdf8; border-radius: 12px; padding: 24px;
                text-align: center; background: #0f172a; cursor: pointer; display: block; }
  .upload-box input { display: none; }
  .btn { background: #3b82f6; color: #fff; border: none; padding: 10px 18px;
         border-radius: 8px; font-size: 0.9rem; cursor: pointer; text-decoration: none; display: inline-block; }
  .btn-sec { background: #334155; color: #f8fafc; padding: 7px 12px; font-size: 0.85rem; }
  .pin-input { width: 100%; background: #0f172a; border: 1px solid #334155; color: #fff;
               padding: 9px 12px; border-radius: 8px; margin-bottom: 10px; }
  .progress-wrap { margin-top: 14px; display: none; }
  .progress-bar-bg { width: 100%; height: 10px; background: #334155; border-radius: 99px; overflow: hidden; }
  .progress-bar { height: 100%; width: 0%; background: #10b981; transition: width 0.1s; }
  .status { margin-top: 8px; font-size: 0.85rem; color: #94a3b8; }
  .file-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; }
  .file-list { list-style: none; padding: 0; margin: 0; }
  .file-item { display: flex; justify-content: space-between; align-items: center; gap: 10px;
               padding: 11px 0; border-bottom: 1px solid #334155; }
  .file-item:last-child { border-bottom: none; }
  .file-name { font-weight: 600; word-break: break-all; font-size: 0.92rem; }
  .file-size { font-size: 0.78rem; color: #94a3b8; margin-top: 2px; }
  .empty { text-align: center; color: #64748b; padding: 18px 0; }
</style>
</head>
<body>
<div class="container">
  <h1>نقل الملفات بين الهاتف والكمبيوتر</h1>
  <div class="card">
    <input type="password" id="pinInput" class="pin-input" placeholder="رمز PIN (اتركه فارغاً إذا لم يكن هناك رمز)" onchange="loadFiles()">
    <h2>إرسال ملفات إلى الكمبيوتر</h2>
    <label class="upload-box">
      <input type="file" id="fileInput" multiple>
      <div style="margin-bottom: 10px; font-weight: 600;">اضغط لاختيار ملفات من الهاتف</div>
      <span class="btn">اختيار الملفات</span>
    </label>
    <div class="progress-wrap" id="progressWrap">
      <div class="progress-bar-bg"><div class="progress-bar" id="progressBar"></div></div>
      <div class="status" id="statusText"></div>
    </div>
  </div>
  <div class="card">
    <div class="file-header">
      <h2 style="margin:0;">ملفات الكمبيوتر (للتحميل)</h2>
      <button class="btn btn-sec" onclick="loadFiles()">تحديث</button>
    </div>
    <ul class="file-list" id="fileList"><li class="empty">جاري التحميل...</li></ul>
  </div>
</div>
<script>
const fileInput = document.getElementById("fileInput");
const pinInput = document.getElementById("pinInput");
const progressWrap = document.getElementById("progressWrap");
const progressBar = document.getElementById("progressBar");
const statusText = document.getElementById("statusText");
const fileList = document.getElementById("fileList");

function escapeHtml(text) {
  const div = document.createElement("div");
  div.textContent = text;
  return div.innerHTML;
}

fileInput.addEventListener("change", async () => {
  const files = Array.from(fileInput.files);
  if (!files.length) return;
  progressWrap.style.display = "block";
  for (let i = 0; i < files.length; i++) {
    const file = files[i];
    statusText.textContent = `بانتظار موافقة الكمبيوتر على: ${file.name}...`;
    progressBar.style.width = "0%";
    try { await uploadSingleFile(file); }
    catch (code) {
      statusText.textContent = code === 401 ? "رمز PIN غير صحيح!" : (code === 403 ? "تم رفض الملف من الكمبيوتر." : `فشل رفع: ${file.name}`);
      return;
    }
  }
  progressBar.style.width = "100%";
  statusText.textContent = `تم إرسال ${files.length} ملف بنجاح.`;
  fileInput.value = "";
  loadFiles();
});

function uploadSingleFile(file) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/upload?name=" + encodeURIComponent(file.name), true);
    if (pinInput.value) xhr.setRequestHeader("X-Pin", pinInput.value);
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) {
        const p = Math.round((e.loaded / e.total) * 100);
        progressBar.style.width = p + "%";
        statusText.textContent = `جاري رفع: ${file.name} (${p}%)`;
      }
    };
    xhr.onload = () => (xhr.status === 200 ? resolve() : reject(xhr.status));
    xhr.onerror = () => reject(0);
    xhr.send(file);
  });
}

async function loadFiles() {
  try {
    const headers = pinInput.value ? {"X-Pin": pinInput.value} : {};
    const res = await fetch("/api/files", {headers});
    if (res.status === 401) {
      fileList.innerHTML = '<li class="empty">أدخل رمز PIN الصحيح بالأعلى لعرض الملفات.</li>';
      return;
    }
    const files = await res.json();
    if (!files.length) {
      fileList.innerHTML = '<li class="empty">لا توجد ملفات في المجلد المشترك.</li>';
      return;
    }
    const pinQ = pinInput.value ? "&pin=" + encodeURIComponent(pinInput.value) : "";
    fileList.innerHTML = files.map(f => `
      <li class="file-item">
        <div>
          <div class="file-name">${escapeHtml(f.name)}</div>
          <div class="file-size">${escapeHtml(f.size)}</div>
        </div>
        <a class="btn" href="/download?name=${encodeURIComponent(f.name)}${pinQ}">تحميل</a>
      </li>
    `).join("");
  } catch {
    fileList.innerHTML = '<li class="empty">تعذر الاتصال بالكمبيوتر.</li>';
  }
}
loadFiles();
</script>
</body>
</html>
"""


class ServerSignals(QObject):
    log_message = Signal(str)
    text_received = Signal(str)
    peers_changed = Signal()
    confirm_receive = Signal(object)
    file_received = Signal(str, str)
    transfer_progress = Signal(str, int)
    remote_cancel = Signal()
    update_available = Signal(int, str)
    update_status = Signal(str)


class ThreadedHTTPServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


CANCEL_TRANSFER = threading.Event()
ACTIVE_SOCKETS = set()
ACTIVE_SOCKETS_LOCK = threading.Lock()


def register_active_socket(sock):
    if sock is None:
        return
    with ACTIVE_SOCKETS_LOCK:
        ACTIVE_SOCKETS.add(sock)


def unregister_active_socket(sock):
    if sock is None:
        return
    with ACTIVE_SOCKETS_LOCK:
        ACTIVE_SOCKETS.discard(sock)


ACTIVE_PEER = {}
ACTIVE_PEER_LOCK = threading.Lock()


def set_active_peer(ip, port, pin=""):
    with ACTIVE_PEER_LOCK:
        ACTIVE_PEER.clear()
        if ip and port:
            ACTIVE_PEER["ip"] = str(ip)
            ACTIVE_PEER["port"] = int(port)
            ACTIVE_PEER["pin"] = pin or ""


def clear_active_peer():
    with ACTIVE_PEER_LOCK:
        ACTIVE_PEER.clear()


def is_cancel_authorized(client_ip):
    with ACTIVE_PEER_LOCK:
        return bool(ACTIVE_PEER) and ACTIVE_PEER.get("ip") == str(client_ip)


def close_socket_immediately(s):
    if s is None:
        return
    try:
        linger = struct.pack("HH", 1, 0) if sys.platform.startswith("win") else struct.pack("ii", 1, 0)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, linger)
    except Exception:
        pass
    try:
        s.shutdown(socket.SHUT_RDWR)
    except Exception:
        pass
    try:
        s.close()
    except Exception:
        pass


def send_remote_cancel():
    with ACTIVE_PEER_LOCK:
        peer = dict(ACTIVE_PEER) if ACTIVE_PEER else None
    if not peer or not peer.get("ip") or not peer.get("port"):
        return

    def _notify():
        try:
            url = f"http://{peer['ip']}:{peer['port']}/cancel"
            headers = {}
            if peer.get("pin"):
                headers["X-Pin"] = peer["pin"]
            req = urllib.request.Request(url, data=b"", method="POST", headers=headers)
            with urllib.request.urlopen(req, timeout=2):
                pass
        except Exception:
            pass

    threading.Thread(target=_notify, daemon=True).start()


def abort_active_sockets():
    CANCEL_TRANSFER.set()
    with ACTIVE_SOCKETS_LOCK:
        sockets = list(ACTIVE_SOCKETS)
        ACTIVE_SOCKETS.clear()
    for s in sockets:
        close_socket_immediately(s)


def sanitize_folder_name(raw, fallback="folder"):
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", str(raw or "")).strip().rstrip(". ")
    if not cleaned or cleaned in (".", ".."):
        return fallback
    return cleaned


def unique_folder_path(base_dir, folder_name):
    safe = sanitize_folder_name(folder_name, "folder")
    candidate = os.path.join(base_dir, safe)
    if not os.path.exists(candidate):
        return candidate
    idx = 1
    while True:
        cand = os.path.join(base_dir, f"{safe} ({idx})")
        if not os.path.exists(cand):
            return cand
        idx += 1


def pack_folder_to_temp_zip(folder_path, folder_name, cancel_event, signals):
    safe_name = sanitize_folder_name(folder_name, "folder")
    fd, tmp_path = tempfile.mkstemp(prefix="localshare_folder_", suffix=".zip")
    os.close(fd)
    file_count = 0
    try:
        entries = []
        empty_dirs = []
        for root_dir, dirs, files in os.walk(folder_path, followlinks=False):
            if cancel_event.is_set():
                raise InterruptedError("cancelled")
            dirs[:] = [d for d in dirs if not os.path.islink(os.path.join(root_dir, d))]
            rel_root = os.path.relpath(root_dir, folder_path)
            if rel_root == ".":
                rel_root = ""
            if not dirs and not files and rel_root:
                empty_dirs.append(rel_root.replace(os.sep, "/"))
            for fname in files:
                fpath = os.path.join(root_dir, fname)
                if os.path.islink(fpath):
                    continue
                rel = os.path.join(rel_root, fname) if rel_root else fname
                entries.append((fpath, rel.replace(os.sep, "/")))

        total = max(1, len(entries))
        last_pct = -1
        with zipfile.ZipFile(tmp_path, mode="w", compression=zipfile.ZIP_STORED, allowZip64=True) as zf:
            for drel in empty_dirs:
                if cancel_event.is_set():
                    raise InterruptedError("cancelled")
                zf.writestr(zipfile.ZipInfo(f"{safe_name}/{drel}/"), b"")

            for idx, (fpath, rel_posix) in enumerate(entries, 1):
                if cancel_event.is_set():
                    raise InterruptedError("cancelled")
                try:
                    st = os.stat(fpath)
                except OSError:
                    continue
                lt = time.localtime(st.st_mtime)
                dt = lt[:6] if lt[0] >= 1980 else (1980, 1, 1, 0, 0, 0)
                zi = zipfile.ZipInfo(f"{safe_name}/{rel_posix}", date_time=dt)
                zi.compress_type = zipfile.ZIP_STORED
                zi.file_size = st.st_size
                force64 = st.st_size >= 2 * 1024 * 1024 * 1024
                with open(fpath, "rb") as src, zf.open(zi, "w", force_zip64=force64) as dst:
                    while True:
                        if cancel_event.is_set():
                            raise InterruptedError("cancelled")
                        chunk = src.read(524288)
                        if not chunk:
                            break
                        dst.write(chunk)
                file_count += 1
                pct = int((idx * 100) / total)
                if pct != last_pct:
                    last_pct = pct
                    signals.transfer_progress.emit(f"📦 جاري تجهيز المجلد: {safe_name} ({pct}%)", pct)
        return tmp_path, file_count
    except Exception:
        try:
            os.remove(tmp_path)
        except Exception:
            pass
        raise


def extract_zip_to_folder(zip_path, base_dir, raw_folder_name):
    safe_folder = sanitize_folder_name(raw_folder_name, "folder")
    valid_items = []
    with zipfile.ZipFile(zip_path, mode="r") as zf:
        for info in zf.infolist():
            norm = info.filename.replace("\\", "/")
            if not norm or "\x00" in norm or norm.startswith("/"):
                continue
            parts = [pt for pt in norm.split("/") if pt not in ("", ".")]
            if not parts or any(pt == ".." or ":" in pt for pt in parts):
                continue
            valid_items.append((info, parts))

        # إزالة المجلد الجذري المشترك داخل الـ zip لتجنب التكرار folder/folder
        strip_prefix = False
        if valid_items:
            first_segs = {parts[0] for _, parts in valid_items}
            if len(first_segs) == 1:
                only_seg = next(iter(first_segs))
                all_have_sub = all((len(parts) > 1 or info.is_dir()) for info, parts in valid_items)
                if all_have_sub and sanitize_folder_name(only_seg, only_seg).lower() == safe_folder.lower():
                    strip_prefix = True
                elif all_have_sub and len(valid_items) > 1:
                    strip_prefix = True

        target_dir = unique_folder_path(base_dir, safe_folder)
        os.makedirs(target_dir, exist_ok=True)
        real_target = os.path.realpath(target_dir)
        extracted_count = 0

        for info, parts in valid_items:
            rel_parts = parts[1:] if strip_prefix else parts
            if not rel_parts:
                continue
            clean_parts = [sanitize_folder_name(pt, "item") for pt in rel_parts]
            dest_path = os.path.join(target_dir, *clean_parts)
            real_dest = os.path.realpath(dest_path)
            if real_dest != real_target and not real_dest.startswith(real_target + os.sep):
                continue
            if info.is_dir():
                os.makedirs(dest_path, exist_ok=True)
            else:
                os.makedirs(os.path.dirname(dest_path), exist_ok=True)
                with zf.open(info, "r") as src, open(dest_path, "wb") as dst:
                    shutil.copyfileobj(src, dst, length=524288)
                extracted_count += 1

    return target_dir, os.path.basename(target_dir), extracted_count


def make_handler(get_shared_dir, get_pin, is_trusted, browse_approved, signals):
    class FileTransferHandler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            return

        def _check_pin(self, parsed):
            expected = get_pin()
            if not expected:
                return True
            header_pin = self.headers.get("X-Pin", "")
            params = urllib.parse.parse_qs(parsed.query)
            query_pin = params.get("pin", [""])[0]
            if header_pin == expected or query_pin == expected:
                return True
            self.send_error(401, "Invalid PIN")
            return False

        def _ask_browse_permission(self):
            sender_id = self.headers.get("X-Sender-Id", "")
            sender_name = urllib.parse.unquote(self.headers.get("X-Sender-Name", f"جهاز ({self.client_address[0]})"))
            browse_key = sender_id or self.client_address[0]
            if (sender_id and is_trusted(sender_id)) or (browse_key in browse_approved):
                return True
            ev = threading.Event()
            req = {
                "action": "browse",
                "event": ev,
                "accepted": False,
                "sender_id": sender_id,
                "sender_name": sender_name,
                "browse_key": browse_key
            }
            signals.confirm_receive.emit(req)
            ev.wait(timeout=60)
            return req["accepted"]

        def _ask_permission(self, sender_id, sender_name, filename, filesize):
            if self.headers.get("X-Is-Folder") == "1":
                _rf = urllib.parse.unquote(self.headers.get("X-Folder-Name", filename))
                _rc = self.headers.get("X-Folder-Count", "?")
                filename = f"📁 مجلد «{_rf}» ({_rc} ملف)"
            if sender_id and is_trusted(sender_id):
                return True
            ev = threading.Event()
            req = {
                "event": ev,
                "accepted": False,
                "sender_id": sender_id,
                "sender_name": sender_name,
                "filename": filename,
                "filesize": filesize
            }
            signals.confirm_receive.emit(req)
            ev.wait(timeout=60)
            return req["accepted"]

        def do_GET(self):
            shared_dir = get_shared_dir()
            parsed = urllib.parse.urlparse(self.path)

            if parsed.path == "/":
                content = HTML_PAGE.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(content)))
                self.end_headers()
                self.wfile.write(content)
                return

            if not self._check_pin(parsed):
                return

            if parsed.path == "/ask":
                params = urllib.parse.parse_qs(parsed.query)
                filename = urllib.parse.unquote(params.get("name", ["ملف"])[0])
                filesize = int(params.get("size", ["0"])[0] or 0)
                sender_id = self.headers.get("X-Sender-Id", "")
                sender_name = urllib.parse.unquote(self.headers.get("X-Sender-Name", "جهاز على الشبكة"))
                if self._ask_permission(sender_id, sender_name, filename, filesize):
                    payload = b'{"status":"accepted"}'
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                else:
                    self.send_error(403, "Rejected by user")
                return

            if parsed.path == "/api/files":
                if not self._ask_browse_permission():
                    self.send_error(403, "Browse rejected by PC")
                    return
                items = []
                if os.path.isdir(shared_dir):
                    for entry in sorted(os.listdir(shared_dir)):
                        full_path = os.path.join(shared_dir, entry)
                        if os.path.isfile(full_path):
                            items.append({
                                "name": entry,
                                "size": format_size(os.path.getsize(full_path))
                            })
                payload = json.dumps(items, ensure_ascii=False).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            elif parsed.path == "/download":
                if not self._ask_browse_permission():
                    self.send_error(403, "Download rejected by PC")
                    return
                params = urllib.parse.parse_qs(parsed.query)
                raw_name = params.get("name", [""])[0]
                safe_name = os.path.basename(urllib.parse.unquote(raw_name))
                file_path = os.path.join(shared_dir, safe_name)

                if not safe_name or not os.path.isfile(file_path):
                    self.send_error(404, "File not found")
                    return

                file_size = os.path.getsize(file_path)
                encoded_name = urllib.parse.quote(safe_name)
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(file_size))
                self.send_header("Content-Disposition", f"attachment; filename*=UTF-8''{encoded_name}")
                self.end_headers()

                CANCEL_TRANSFER.clear()
                try:
                    _sp = int(self.headers.get("X-Sender-Port", "8080"))
                except ValueError:
                    _sp = 8080
                set_active_peer(self.client_address[0], _sp, "")
                register_active_socket(self.connection)
                sent = 0
                last_pct = -1
                signals.transfer_progress.emit(f"⬆ جاري التحميل للهاتف: {safe_name} (0%)", 0)
                try:
                    with open(file_path, "rb") as f:
                        while True:
                            if CANCEL_TRANSFER.is_set():
                                break
                            chunk = f.read(524288)
                            if not chunk:
                                break
                            self.wfile.write(chunk)
                            sent += len(chunk)
                            if file_size > 0 and not CANCEL_TRANSFER.is_set():
                                pct = int((sent * 100) / file_size)
                                if pct != last_pct:
                                    last_pct = pct
                                    signals.transfer_progress.emit(f"⬆ جاري التحميل للهاتف: {safe_name} ({pct}%)", pct)
                    if CANCEL_TRANSFER.is_set():
                        signals.log_message.emit(f"✖ تم إلغاء تحميل \"{safe_name}\" للهاتف.")
                    else:
                        signals.log_message.emit(f"⬇ تم تحميله للهاتف: {safe_name} ({format_size(file_size)})")
                except (BrokenPipeError, ConnectionResetError, OSError, ValueError):
                    if CANCEL_TRANSFER.is_set():
                        signals.log_message.emit(f"✖ تم إلغاء تحميل \"{safe_name}\" للهاتف.")
                    else:
                        signals.log_message.emit(f"✗ انقطع الاتصال أثناء تحميل \"{safe_name}\" للهاتف.")
                finally:
                    unregister_active_socket(self.connection)
                    clear_active_peer()
                    signals.transfer_progress.emit("", -1)
            else:
                self.send_error(404, "Not found")

        def do_POST(self):
            if urllib.parse.urlparse(self.path).path == "/cancel":
                if is_cancel_authorized(self.client_address[0]):
                    signals.remote_cancel.emit()
                    body = b'{"status":"cancelled"}'
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_error(403, "Forbidden")
                return
            shared_dir = get_shared_dir()
            parsed = urllib.parse.urlparse(self.path)
            if not self._check_pin(parsed):
                return

            if parsed.path == "/text":
                content_length = int(self.headers.get("Content-Length", 0))
                body = self.rfile.read(content_length).decode("utf-8", errors="replace")
                signals.text_received.emit(body)
                response = json.dumps({"status": "ok"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)
                return

            if parsed.path != "/upload":
                self.send_error(404, "Not found")
                return

            params = urllib.parse.parse_qs(parsed.query)
            raw_name = params.get("name", ["uploaded_file"])[0]
            filename = urllib.parse.unquote(raw_name)
            content_length = int(self.headers.get("Content-Length", 0))

            # إذا جاء الطلب من المتصفح بدون /ask مسبق، نطلب الإذن هنا
            if self.headers.get("X-Asked") != "1":
                sender_id = self.headers.get("X-Sender-Id", "")
                sender_name = urllib.parse.unquote(self.headers.get("X-Sender-Name", "متصفح الهاتف"))
                if not self._ask_permission(sender_id, sender_name, filename, content_length):
                    self.send_error(403, "Rejected")
                    return

            os.makedirs(shared_dir, exist_ok=True)
            save_path, saved_name = get_unique_path(shared_dir, filename)

            CANCEL_TRANSFER.clear()
            try:
                _sp = int(self.headers.get("X-Sender-Port", "8080"))
            except ValueError:
                _sp = 8080
            set_active_peer(self.client_address[0], _sp, "")
            register_active_socket(self.connection)
            remaining = content_length
            received = 0
            last_pct = -1
            was_cancelled = False
            conn_error = False
            signals.transfer_progress.emit(f"⬇ جاري استلام: {saved_name} (0%)", 0)
            try:
                with open(save_path, "wb") as f:
                    while remaining > 0:
                        if CANCEL_TRANSFER.is_set():
                            was_cancelled = True
                            break
                        chunk = getattr(self.rfile, "read1", self.rfile.read)(min(524288, remaining))
                        if not chunk:
                            break
                        f.write(chunk)
                        remaining -= len(chunk)
                        received += len(chunk)
                        if content_length > 0 and not CANCEL_TRANSFER.is_set():
                            pct = int((received * 100) / content_length)
                            if pct != last_pct:
                                last_pct = pct
                                signals.transfer_progress.emit(f"⬇ جاري استلام: {saved_name} ({pct}%)", pct)
            except (OSError, ConnectionResetError, BrokenPipeError, ValueError):
                if CANCEL_TRANSFER.is_set():
                    was_cancelled = True
                else:
                    conn_error = True
            finally:
                unregister_active_socket(self.connection)
                clear_active_peer()
                signals.transfer_progress.emit("", -1)

            if was_cancelled or CANCEL_TRANSFER.is_set():
                try:
                    os.remove(save_path)
                except Exception:
                    pass
                signals.log_message.emit(f"✖ تم إلغاء استلام \"{saved_name}\".")
                return

            if conn_error or remaining > 0:
                try:
                    os.remove(save_path)
                except Exception:
                    pass
                signals.log_message.emit(f"✗ فشل استلام \"{saved_name}\": انقطع الاتصال قبل اكتمال الملف.")
                return

            signals.log_message.emit(f"⬆ تم استلامه: {saved_name} ({format_size(content_length)})")
            signals.file_received.emit(save_path, saved_name)

            response = json.dumps({"status": "ok", "filename": saved_name}, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            self.wfile.write(response)

    return FileTransferHandler


class FileTransferWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.cfg = load_config()
        self.shared_dir = self.cfg.get("shared_dir", DEFAULT_SHARED_DIR)
        self.device_name = self.cfg.get("device_name", socket.gethostname())
        self.pin = self.cfg.get("pin", "")
        self.trusted_devices = self.cfg.get("trusted_devices", {})
        self.browse_approved = set()
        self.peer_pins = {}

        self.peers = {}
        self.peers_lock = threading.Lock()

        self.setWindowTitle("نقل الملفات المحلي — Local Share")
        if os.path.exists(ICON_PATH):
            self.setWindowIcon(QIcon(ICON_PATH))
        self.setMinimumSize(700, 740)
        self.setLayoutDirection(Qt.RightToLeft)

        self.server = None
        self.udp_stop = None
        self.signals = ServerSignals()
        self.signals.log_message.connect(self.append_log)
        self.signals.text_received.connect(self.on_text_received)
        self.signals.peers_changed.connect(self.refresh_peers_ui)
        self.signals.confirm_receive.connect(self.on_confirm_receive)
        self.signals.file_received.connect(self.on_file_received)
        QTimer.singleShot(0, self._enable_window_drop)
        self.signals.transfer_progress.connect(self.on_transfer_progress)
        self.signals.remote_cancel.connect(self.on_remote_cancel)
        self.signals.update_available.connect(self.on_update_available)
        self.signals.update_status.connect(self.on_update_status)
        self.last_received_path = None
        self.cancel_transfer_event = threading.Event()
        self.active_send_conn = None

        self._build_ui()
        self._apply_styles()
        self.start_server()

        self.prune_timer = QTimer(self)
        self.prune_timer.timeout.connect(self.refresh_peers_ui)
        self.prune_timer.start(4000)

    def _build_ui(self):
        central = QWidget()
        self.setCentralWidget(central)
        root = QVBoxLayout(central)
        root.setContentsMargins(16, 16, 16, 16)
        root.setSpacing(10)

        # Header
        header_row = QHBoxLayout()
        title = QLabel("نقل الملفات المحلي — Local Share")
        title.setObjectName("titleLabel")
        self.status_badge = QLabel("● متوقف")
        self.status_badge.setObjectName("badgeStopped")
        header_row.addWidget(title)
        header_row.addStretch()
        header_row.addWidget(self.status_badge)
        root.addLayout(header_row)

        # Settings Card
        cfg_card = QFrame()
        cfg_card.setObjectName("card")
        cfg_row = QHBoxLayout(cfg_card)
        cfg_row.setContentsMargins(12, 10, 12, 10)
        cfg_row.setSpacing(8)

        cfg_row.addWidget(QLabel("اسم الجهاز:"))
        self.name_input = QLineEdit(self.device_name)
        cfg_row.addWidget(self.name_input, 2)

        cfg_row.addWidget(QLabel("رمز PIN:"))
        self.pin_input = QLineEdit(self.pin)
        self.pin_input.setPlaceholderText("اختياري")
        self.pin_input.setMaxLength(12)
        cfg_row.addWidget(self.pin_input, 1)

        save_cfg_btn = QPushButton("حفظ")
        save_cfg_btn.setObjectName("successBtn")
        save_cfg_btn.clicked.connect(self.save_settings)
        cfg_row.addWidget(save_cfg_btn)

        trusted_btn = QPushButton("الأجهزة الموثوقة")
        trusted_btn.setObjectName("secBtn")
        trusted_btn.clicked.connect(self.manage_trusted_devices)
        cfg_row.addWidget(trusted_btn)

        update_btn = QPushButton("🔄 تحديث")
        update_btn.setObjectName("primaryBtn")
        update_btn.clicked.connect(self.check_for_updates)
        cfg_row.addWidget(update_btn)
        root.addWidget(cfg_card)

        # Discovered Phones Card
        peers_card = QFrame()
        peers_card.setObjectName("card")
        peers_layout = QVBoxLayout(peers_card)
        peers_layout.setContentsMargins(12, 10, 12, 10)
        peers_layout.setSpacing(8)

        p_title = QLabel("الأجهزة المتصلة على الشبكة (إرسال مباشر)")
        p_title.setObjectName("sectionTitle")
        peers_layout.addWidget(p_title)

        self.peers_scroll = QScrollArea()
        self.peers_scroll.setWidgetResizable(True)
        self.peers_scroll.setMaximumHeight(145)
        self.peers_scroll.setFrameShape(QFrame.NoFrame)
        self.peers_container = QWidget()
        self.peers_vbox = QVBoxLayout(self.peers_container)
        self.peers_vbox.setContentsMargins(0, 0, 0, 0)
        self.peers_vbox.setSpacing(6)
        self.peers_scroll.setWidget(self.peers_container)
        peers_layout.addWidget(self.peers_scroll)
        root.addWidget(peers_card)

        # Connection & Shared Folder Card
        conn_card = QFrame()
        conn_card.setObjectName("card")
        conn_layout = QHBoxLayout(conn_card)
        conn_layout.setContentsMargins(12, 12, 12, 12)
        conn_layout.setSpacing(12)

        info_col = QVBoxLayout()
        info_col.setSpacing(8)

        url_row = QHBoxLayout()
        self.url_input = QLineEdit()
        self.url_input.setReadOnly(True)
        self.url_input.setLayoutDirection(Qt.LeftToRight)
        copy_btn = QPushButton("نسخ الرابط")
        copy_btn.setObjectName("secBtn")
        copy_btn.clicked.connect(self.copy_url)
        url_row.addWidget(self.url_input, 1)
        url_row.addWidget(copy_btn)
        info_col.addLayout(url_row)

        folder_row = QHBoxLayout()
        self.folder_input = QLineEdit(self.shared_dir)
        self.folder_input.setReadOnly(True)
        self.folder_input.setLayoutDirection(Qt.LeftToRight)
        change_btn = QPushButton("تغيير")
        change_btn.setObjectName("secBtn")
        change_btn.clicked.connect(self.choose_folder)
        open_btn = QPushButton("فتح")
        open_btn.setObjectName("secBtn")
        open_btn.clicked.connect(self.open_folder)
        folder_row.addWidget(self.folder_input, 1)
        folder_row.addWidget(change_btn)
        folder_row.addWidget(open_btn)
        info_col.addLayout(folder_row)

        btn_row = QHBoxLayout()
        add_btn = QPushButton("📤 إضافة ملفات للمجلد المشترك")
        add_btn.setObjectName("primaryBtn")
        add_btn.clicked.connect(self.add_files_to_share)
        self.toggle_btn = QPushButton("إيقاف الخادم")
        self.toggle_btn.setObjectName("dangerBtn")
        self.toggle_btn.clicked.connect(self.toggle_server)
        btn_row.addWidget(add_btn, 1)
        btn_row.addWidget(self.toggle_btn)
        info_col.addLayout(btn_row)

        self.qr_label = QLabel()
        self.qr_label.setFixedSize(124, 124)
        self.qr_label.setAlignment(Qt.AlignCenter)
        self.qr_label.setObjectName("qrBox")

        conn_layout.addLayout(info_col, 1)
        conn_layout.addWidget(self.qr_label)
        root.addWidget(conn_card)

        # Transfer Progress Card
        self.progress_card = QFrame()
        self.progress_card.setObjectName("card")
        prog_layout = QVBoxLayout(self.progress_card)
        prog_layout.setContentsMargins(12, 8, 12, 8)
        prog_layout.setSpacing(6)
        prog_top = QHBoxLayout()
        self.progress_lbl = QLabel("")
        self.progress_lbl.setStyleSheet("font-weight: bold; color: #38bdf8;")
        self.cancel_btn = QPushButton("✖ إلغاء")
        self.cancel_btn.setObjectName("dangerBtn")
        self.cancel_btn.clicked.connect(self.cancel_current_transfer)
        prog_top.addWidget(self.progress_lbl, 1)
        prog_top.addWidget(self.cancel_btn)
        self.progress_bar = QProgressBar()
        self.progress_bar.setRange(0, 100)
        self.progress_bar.setTextVisible(False)
        self.progress_bar.setFixedHeight(10)
        prog_layout.addLayout(prog_top)
        prog_layout.addWidget(self.progress_bar)
        self.progress_card.hide()
        root.addWidget(self.progress_card)

        # Drag & Drop Banner
        self.drop_banner = QLabel("📥 اسحب الملفات أو المجلدات وأفلتها هنا للإرسال السريع")
        self.drop_banner.setAlignment(Qt.AlignCenter)
        self.drop_banner.setStyleSheet(
            "QLabel { background-color: #0f172a; color: #94a3b8; "
            "border: 2px dashed #334155; border-radius: 10px; "
            "padding: 8px; font-weight: bold; }"
        )
        root.addWidget(self.drop_banner)
        folder_btn_row = QHBoxLayout()
        send_folder_btn = QPushButton("📁 إرسال مجلد كامل إلى جهاز متصل")
        send_folder_btn.setObjectName("primaryBtn")
        send_folder_btn.clicked.connect(self.pick_and_send_folder)
        folder_btn_row.addWidget(send_folder_btn)
        root.addLayout(folder_btn_row)

        # Recent Received File Card
        self.recent_file_card = QFrame()
        self.recent_file_card.setObjectName("card")
        recent_row = QHBoxLayout(self.recent_file_card)
        recent_row.setContentsMargins(12, 8, 12, 8)
        self.recent_file_lbl = QLabel("")
        self.recent_file_lbl.setStyleSheet("font-weight: bold; color: #34d399;")
        open_recent_btn = QPushButton("📂 فتح الملف الآن")
        open_recent_btn.setObjectName("successBtn")
        open_recent_btn.clicked.connect(self.open_recent_file)
        recent_row.addWidget(self.recent_file_lbl, 1)
        recent_row.addWidget(open_recent_btn)
        self.recent_file_card.hide()
        root.addWidget(self.recent_file_card)

        # Activity Log Card
        log_card = QFrame()
        log_card.setObjectName("card")
        log_layout = QVBoxLayout(log_card)
        log_layout.setContentsMargins(12, 10, 12, 10)
        log_layout.setSpacing(6)

        log_header = QHBoxLayout()
        l_title = QLabel("سجل النشاط")
        l_title.setObjectName("sectionTitle")
        clear_btn = QPushButton("مسح السجل")
        clear_btn.setObjectName("secBtn")
        clear_btn.clicked.connect(lambda: self.log_box.clear())
        log_header.addWidget(l_title)
        log_header.addStretch()
        log_header.addWidget(clear_btn)
        log_layout.addLayout(log_header)

        self.log_box = QTextEdit()
        self.log_box.setReadOnly(True)
        log_layout.addWidget(self.log_box)
        root.addWidget(log_card, 1)

        self.refresh_peers_ui()

    def _apply_styles(self):
        self.setStyleSheet("""
            QMainWindow, QWidget {
                background-color: #0f172a;
                color: #f8fafc;
                font-family: "Segoe UI", "Noto Sans Arabic", sans-serif;
                font-size: 13px;
            }
            #titleLabel { font-size: 19px; font-weight: bold; color: #38bdf8; }
            #sectionTitle { font-size: 13px; font-weight: bold; color: #e2e8f0; }
            #mutedLabel { color: #94a3b8; }
            #card { background-color: #1e293b; border: 1px solid #334155; border-radius: 12px; }
            #peerRow { background-color: #0f172a; border: 1px solid #334155; border-radius: 9px; }
            #badgeRunning {
                background-color: #064e3b; color: #34d399;
                padding: 5px 12px; border-radius: 12px; font-weight: bold;
            }
            #badgeStopped {
                background-color: #450a0a; color: #f87171;
                padding: 5px 12px; border-radius: 12px; font-weight: bold;
            }
            #qrBox { background-color: #ffffff; border-radius: 10px; color: #0f172a; padding: 4px; }
            QLineEdit, QTextEdit {
                background-color: #0f172a; border: 1px solid #334155;
                border-radius: 8px; padding: 6px 10px; color: #f1f5f9;
            }
            QPushButton { border: none; border-radius: 8px; padding: 7px 12px; font-weight: bold; }
            #primaryBtn { background-color: #3b82f6; color: #ffffff; }
            #primaryBtn:hover { background-color: #2563eb; }
            #successBtn { background-color: #10b981; color: #ffffff; }
            #successBtn:hover { background-color: #059669; }
            #dangerBtn { background-color: #ef4444; color: #ffffff; }
            #dangerBtn:hover { background-color: #dc2626; }
            #secBtn { background-color: #334155; color: #f8fafc; }
            #secBtn:hover { background-color: #475569; }
            QProgressBar {
                background-color: #334155;
                border: none;
                border-radius: 5px;
            }
            QProgressBar::chunk {
                background-color: #10b981;
                border-radius: 5px;
            }
        """)

    def on_confirm_receive(self, req):
        if req.get("action") == "browse":
            box = QMessageBox(self)
            box.setWindowTitle("طلب تصفح ملفات الكمبيوتر")
            box.setText(
                f"الجهاز «{req['sender_name']}» يطلب الدخول إلى المجلد المشترك وتصفح ملفاتك.\n\n"
                f"هل تسمح له بذلك؟"
            )
            btn_allow = box.addButton("سماح لهذه الجلسة", QMessageBox.AcceptRole)
            btn_always = None
            if req["sender_id"]:
                btn_always = box.addButton("سماح دائماً (موثوق)", QMessageBox.ActionRole)
            box.addButton("رفض", QMessageBox.RejectRole)
            box.exec_()

            clicked = box.clickedButton()
            if clicked == btn_allow:
                req["accepted"] = True
                self.browse_approved.add(req["browse_key"])
                self.append_log(f"✓ تم السماح لـ «{req['sender_name']}» بتصفح المجلد لهذه الجلسة.")
            elif btn_always is not None and clicked == btn_always:
                req["accepted"] = True
                self.browse_approved.add(req["browse_key"])
                self.trusted_devices[req["sender_id"]] = req["sender_name"]
                self.cfg["trusted_devices"] = self.trusted_devices
                save_config(self.cfg)
                self.append_log(f"★ تم إضافة «{req['sender_name']}» للأجهزة الموثوقة.")
            else:
                req["accepted"] = False
                self.append_log(f"✖ تم رفض طلب تصفح الملفات من «{req['sender_name']}».")
            req["event"].set()
            return

        box = QMessageBox(self)
        box.setWindowTitle("طلب استلام ملف")
        box.setText(
            f"الجهاز «{req['sender_name']}» يريد إرسال الملف:\n\n"
            f"📄 {req['filename']}\n"
            f"📦 الحجم: {format_size(req['filesize'])}"
        )
        btn_accept = box.addButton("قبول", QMessageBox.AcceptRole)
        btn_always = None
        if req["sender_id"]:
            btn_always = box.addButton("قبول دائماً من هذا الجهاز", QMessageBox.ActionRole)
        box.addButton("رفض", QMessageBox.RejectRole)
        box.exec_()

        clicked = box.clickedButton()
        if clicked == btn_accept:
            req["accepted"] = True
        elif btn_always is not None and clicked == btn_always:
            req["accepted"] = True
            self.trusted_devices[req["sender_id"]] = req["sender_name"]
            self.cfg["trusted_devices"] = self.trusted_devices
            save_config(self.cfg)
            self.append_log(f"★ تم إضافة «{req['sender_name']}» إلى الأجهزة الموثوقة (استلام تلقائي).")
        else:
            req["accepted"] = False
            self.append_log(f"✖ تم رفض استلام «{req['filename']}» من {req['sender_name']}.")
        req["event"].set()

    def manage_trusted_devices(self):
        if not self.trusted_devices:
            QMessageBox.information(self, "الأجهزة الموثوقة", "لا توجد أجهزة موثوقة حالياً.")
            return
        items = [f"{name}  ({did})" for did, name in self.trusted_devices.items()]
        keys = list(self.trusted_devices.keys())
        choice, ok = QInputDialog.getItem(
            self, "الأجهزة الموثوقة", "اختر جهازاً لإزالته من قائمة القبول التلقائي:", items, 0, False
        )
        if ok and choice:
            idx = items.index(choice)
            removed_name = self.trusted_devices.pop(keys[idx], "")
            self.cfg["trusted_devices"] = self.trusted_devices
            save_config(self.cfg)
            self.append_log(f"🗑 تم إزالة «{removed_name}» من الأجهزة الموثوقة.")

    def _get_peer_pin(self, peer):
        if not peer.get("pin_required"):
            return ""
        pid = peer["id"]
        if pid in self.peer_pins:
            return self.peer_pins[pid]
        pin, ok = QInputDialog.getText(
            self,
            "رمز PIN مطلوب",
            f"الجهاز «{peer['name']}» محمي برمز PIN.\nأدخل الرمز للمتابعة:",
            QLineEdit.Password
        )
        if not ok or not pin.strip():
            return None
        self.peer_pins[pid] = pin.strip()
        return self.peer_pins[pid]

    def save_settings(self):
        new_name = self.name_input.text().strip() or socket.gethostname()
        new_pin = self.pin_input.text().strip()
        self.device_name = new_name
        self.pin = new_pin
        self.cfg["device_name"] = new_name
        self.cfg["pin"] = new_pin
        save_config(self.cfg)
        pin_msg = "مفعّل 🔒" if new_pin else "غير مفعّل"
        self.append_log(f"✓ تم الحفظ — الاسم: {new_name} | رمز PIN: {pin_msg}")

    def refresh_peers_ui(self):
        now = time.time()
        with self.peers_lock:
            stale = [k for k, v in self.peers.items() if now - v["last_seen"] > 8]
            for k in stale:
                del self.peers[k]
            active = list(self.peers.values())

        while self.peers_vbox.count():
            item = self.peers_vbox.takeAt(0)
            w = item.widget()
            if w:
                w.deleteLater()

        if not active:
            lbl = QLabel("جاري البحث عن الهواتف على نفس الشبكة... (افتح تطبيق Local Share على الهاتف)")
            lbl.setObjectName("mutedLabel")
            lbl.setAlignment(Qt.AlignCenter)
            lbl.setStyleSheet("padding: 16px; color: #64748b;")
            self.peers_vbox.addWidget(lbl)
            return

        for peer in active:
            row_frame = QFrame()
            row_frame.setObjectName("peerRow")
            row_layout = QHBoxLayout(row_frame)
            row_layout.setContentsMargins(10, 8, 10, 8)

            lock_icon = " 🔒" if peer.get("pin_required") else ""
            info_lbl = QLabel(f"📱  {peer['name']}{lock_icon}   ({peer['os']} • {peer['ip']})")
            info_lbl.setStyleSheet("font-weight: bold; background: transparent;")

            btn_file = QPushButton("إرسال ملف")
            btn_file.setObjectName("primaryBtn")
            btn_file.clicked.connect(lambda _, p=peer: self.push_files_to_peer(p))

            btn_text = QPushButton("إرسال نص")
            btn_text.setObjectName("successBtn")
            btn_text.clicked.connect(lambda _, p=peer: self.push_text_to_peer(p))

            row_layout.addWidget(info_lbl, 1)
            row_layout.addWidget(btn_file)
            row_layout.addWidget(btn_text)
            self.peers_vbox.addWidget(row_frame)

    def push_files_to_peer(self, peer):
        pin = self._get_peer_pin(peer)
        if pin is None:
            return
        files, _ = QFileDialog.getOpenFileNames(self, f"اختر ملفات لإرسالها إلى {peer['name']}")
        if not files:
            return
        threading.Thread(target=self._send_files_worker, args=(peer, files, pin), daemon=True).start()

    def _send_files_worker(self, peer, files, pin):
        self.cancel_transfer_event.clear()
        CANCEL_TRANSFER.clear()
        enc_sender = urllib.parse.quote(self.device_name)

        for file_path in files:
            if self.cancel_transfer_event.is_set():
                break

            is_folder = os.path.isdir(file_path)
            tmp_zip_path = None
            folder_name = ""
            folder_count = 0

            try:
                if is_folder:
                    folder_name = sanitize_folder_name(os.path.basename(os.path.normpath(file_path)), "folder")
                    self.signals.log_message.emit(f"📦 جاري تجهيز المجلد: {folder_name}...")
                    self.signals.transfer_progress.emit(f"📦 جاري تجهيز المجلد: {folder_name} (0%)", 0)
                    try:
                        tmp_zip_path, folder_count = pack_folder_to_temp_zip(
                            file_path, folder_name, self.cancel_transfer_event, self.signals
                        )
                    except InterruptedError:
                        self.signals.log_message.emit(f"✖ تم إلغاء تجهيز المجلد «{folder_name}».")
                        break
                    except Exception as ex:
                        self.signals.log_message.emit(f"✗ تعذر تجهيز المجلد «{folder_name}»: {ex}")
                        continue
                    send_path = tmp_zip_path
                    filename = f"{folder_name}.zip"
                    ask_name = folder_name
                    file_size = os.path.getsize(send_path)
                    display_label = f"مجلد «{folder_name}» ({folder_count} ملف)"
                else:
                    send_path = file_path
                    filename = os.path.basename(file_path)
                    ask_name = filename
                    file_size = os.path.getsize(send_path)
                    display_label = f"\"{filename}\""

                self.signals.transfer_progress.emit("", -1)
                self.signals.log_message.emit(f"⏳ بانتظار موافقة {peer['name']} على {display_label}...")

                # 1. طلب الإذن قبل الإرسال
                ask_conn = http.client.HTTPConnection(peer["ip"], peer["port"], timeout=65)
                ask_query = f"/ask?name={urllib.parse.quote(ask_name)}&size={file_size}"
                if is_folder:
                    ask_query += f"&is_folder=1&count={folder_count}"
                ask_conn.putrequest("GET", ask_query)
                ask_conn.putheader("X-Sender-Id", SELF_ID)
                ask_conn.putheader("X-Sender-Name", enc_sender)
                if is_folder:
                    ask_conn.putheader("X-Is-Folder", "1")
                    ask_conn.putheader("X-Folder-Name", urllib.parse.quote(folder_name))
                    ask_conn.putheader("X-Folder-Count", str(folder_count))
                if pin:
                    ask_conn.putheader("X-Pin", pin)
                ask_conn.endheaders()
                ask_resp = ask_conn.getresponse()
                ask_code = ask_resp.status
                ask_resp.read()
                ask_conn.close()

                if self.cancel_transfer_event.is_set():
                    break
                if ask_code == 401:
                    pin_cache = getattr(self, "peer_pins", None)
                    if isinstance(pin_cache, dict):
                        pin_cache.pop(peer.get("id"), None)
                    self.signals.log_message.emit(f"🔒 رمز PIN غير صحيح لجهاز {peer['name']}. أعد المحاولة.")
                    break
                if ask_code == 403:
                    self.signals.log_message.emit(f"✖ رفض {peer['name']} استلام {display_label}.")
                    continue
                if ask_code != 200:
                    self.signals.log_message.emit(f"✗ تعذر الإرسال إلى {peer['name']} (رمز {ask_code})")
                    continue

                # 2. إرسال الملف أو المجلد بعد الموافقة
                set_active_peer(peer["ip"], peer["port"], pin)
                conn = http.client.HTTPConnection(peer["ip"], peer["port"], timeout=20)
                self.active_send_conn = conn
                conn.putrequest("POST", f"/upload?name={urllib.parse.quote(filename)}")
                conn.putheader("Content-Length", str(file_size))
                conn.putheader("X-Sender-Id", SELF_ID)
                conn.putheader("X-Sender-Name", enc_sender)
                conn.putheader("X-Asked", "1")
                conn.putheader("X-Sender-Port", str(PORT))
                if is_folder:
                    conn.putheader("X-Is-Folder", "1")
                    conn.putheader("X-Folder-Name", urllib.parse.quote(folder_name))
                    conn.putheader("X-Folder-Count", str(folder_count))
                if pin:
                    conn.putheader("X-Pin", pin)
                conn.endheaders()

                sent = 0
                last_pct = -1
                lbl_prefix = "📁 جاري إرسال مجلد:" if is_folder else "⬆ جاري إرسال:"
                lbl_name = folder_name if is_folder else filename
                self.signals.transfer_progress.emit(f"{lbl_prefix} {lbl_name} (0%)", 0)
                with open(send_path, "rb") as f:
                    while True:
                        if self.cancel_transfer_event.is_set():
                            break
                        chunk = f.read(524288)
                        if not chunk:
                            break
                        conn.send(chunk)
                        sent += len(chunk)
                        if file_size > 0:
                            pct = int((sent * 100) / file_size)
                            if pct != last_pct:
                                last_pct = pct
                                self.signals.transfer_progress.emit(f"{lbl_prefix} {lbl_name} ({pct}%)", pct)
                if self.cancel_transfer_event.is_set():
                    conn.close()
                    break
                if is_folder and getattr(conn, "sock", None) is not None:
                    try:
                        conn.sock.settimeout(120)
                    except Exception:
                        pass
                resp = conn.getresponse()
                code = resp.status
                resp.read()
                conn.close()
                if code == 200:
                    self.signals.log_message.emit(f"✓ تم إرسال {display_label} ({format_size(file_size)}) إلى {peer['name']}")
                else:
                    self.signals.log_message.emit(f"✗ فشل إرسال {display_label} إلى {peer['name']} (رمز {code})")
            except Exception as e:
                if self.cancel_transfer_event.is_set():
                    break
                self.signals.log_message.emit(f"✗ فشل الإرسال إلى {peer['name']}: انقطع الاتصال ({e})")
                break
            finally:
                self.active_send_conn = None
                clear_active_peer()
                self.signals.transfer_progress.emit("", -1)
                if tmp_zip_path:
                    try:
                        os.remove(tmp_zip_path)
                    except Exception:
                        pass

    def push_text_to_peer(self, peer):
        pin = self._get_peer_pin(peer)
        if pin is None:
            return
        text, ok = QInputDialog.getMultiLineText(
            self, f"إرسال نص إلى {peer['name']}", "اكتب أو الصق النص أو الرابط:"
        )
        if not ok or not text.strip():
            return
        threading.Thread(target=self._send_text_worker, args=(peer, text.strip(), pin), daemon=True).start()

    def _send_text_worker(self, peer, text, pin):
        try:
            data = text.encode("utf-8")
            conn = http.client.HTTPConnection(peer["ip"], peer["port"], timeout=15)
            headers = {
                "Content-Type": "text/plain; charset=utf-8",
                "Content-Length": str(len(data)),
                "X-Sender-Id": SELF_ID,
                "X-Sender-Name": urllib.parse.quote(self.device_name)
            }
            if pin:
                headers["X-Pin"] = pin
            conn.request("POST", "/text", body=data, headers=headers)
            resp = conn.getresponse()
            code = resp.status
            resp.read()
            conn.close()
            if code == 200:
                self.signals.log_message.emit(f"💬 تم إرسال النص إلى {peer['name']} ✓")
            elif code == 401:
                self.peer_pins.pop(peer["id"], None)
                self.signals.log_message.emit(f"🔒 رمز PIN غير صحيح لجهاز {peer['name']}. أعد المحاولة.")
            else:
                self.signals.log_message.emit(f"✗ فشل إرسال النص (رمز {code})")
        except Exception as e:
            self.signals.log_message.emit(f"✗ خطأ أثناء إرسال النص: {e}")

    def add_files_to_share(self):
        files, _ = QFileDialog.getOpenFileNames(self, "اختر ملفات لإضافتها للمجلد المشترك")
        if not files:
            return
        os.makedirs(self.shared_dir, exist_ok=True)
        copied = 0
        for src in files:
            try:
                dst, _ = get_unique_path(self.shared_dir, os.path.basename(src))
                shutil.copy2(src, dst)
                copied += 1
            except Exception as e:
                self.append_log(f"✗ تعذر نسخ {os.path.basename(src)}: {e}")
        if copied:
            self.append_log(f"📤 تم إضافة {copied} ملف إلى المجلد المشترك.")

    def update_qr(self, url):
        if not HAS_QR:
            self.qr_label.setText("ثبّت qrcode")
            return
        qr = qrcode.QRCode(box_size=4, border=2)
        qr.add_data(url)
        qr.make(fit=True)
        img = qr.make_image(fill_color="black", back_color="white")
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        pix = QPixmap()
        pix.loadFromData(buf.getvalue())
        self.qr_label.setPixmap(pix.scaled(114, 114, Qt.KeepAspectRatio, Qt.SmoothTransformation))

    def start_server(self):
        if self.server is not None:
            return
        try:
            handler = make_handler(
                lambda: self.shared_dir,
                lambda: self.pin,
                lambda sid: sid in self.trusted_devices,
                self.browse_approved,
                self.signals
            )
            self.server = ThreadedHTTPServer(("0.0.0.0", PORT), handler)
            threading.Thread(target=self.server.serve_forever, daemon=True).start()

            self.udp_stop = threading.Event()
            threading.Thread(
                target=start_udp_broadcast,
                args=(self.udp_stop, lambda: self.device_name, lambda: self.pin),
                daemon=True
            ).start()
            threading.Thread(
                target=start_udp_listener,
                args=(self.udp_stop, self.peers, self.peers_lock, self.signals),
                daemon=True
            ).start()

            url = f"http://{get_local_ip()}:{PORT}"
            self.url_input.setText(url)
            self.update_qr(url)

            self.status_badge.setText("● يعمل الآن")
            self.status_badge.setObjectName("badgeRunning")
            self.toggle_btn.setText("إيقاف الخادم")
            self.toggle_btn.setObjectName("dangerBtn")
            self._refresh_widget_styles()
            self.append_log(f"✓ يعمل الآن باسم ({self.device_name}) على: {url}")
        except OSError as e:
            QMessageBox.critical(self, "خطأ في التشغيل", f"تعذر تشغيل الخادم على المنفذ {PORT}:\n{e}")

    def stop_server(self):
        if self.udp_stop:
            self.udp_stop.set()
            self.udp_stop = None
        if self.server is None:
            return
        self.server.shutdown()
        self.server.server_close()
        self.server = None

        self.status_badge.setText("● متوقف")
        self.status_badge.setObjectName("badgeStopped")
        self.toggle_btn.setText("تشغيل الخادم")
        self.toggle_btn.setObjectName("primaryBtn")
        self._refresh_widget_styles()
        self.append_log("■ تم إيقاف الخادم.")

    def toggle_server(self):
        if self.server is None:
            self.start_server()
        else:
            self.stop_server()

    def _refresh_widget_styles(self):
        for w in (self.status_badge, self.toggle_btn):
            w.style().unpolish(w)
            w.style().polish(w)

    def copy_url(self):
        QApplication.clipboard().setText(self.url_input.text())
        self.append_log("📋 تم نسخ الرابط إلى الحافظة.")

    def choose_folder(self):
        folder = QFileDialog.getExistingDirectory(self, "اختر المجلد المشترك", self.shared_dir)
        if folder:
            self.shared_dir = folder
            self.cfg["shared_dir"] = folder
            save_config(self.cfg)
            self.folder_input.setText(folder)
            self.append_log(f"📁 تم تغيير المجلد المشترك إلى: {folder}")

    def open_folder(self):
        os.makedirs(self.shared_dir, exist_ok=True)
        QDesktopServices.openUrl(QUrl.fromLocalFile(self.shared_dir))

    def on_remote_cancel(self):
        self.cancel_transfer_event.set()
        conn = self.active_send_conn
        if conn is not None:
            try:
                close_socket_immediately(getattr(conn, "sock", None))
            except Exception:
                pass
            try:
                conn.close()
            except Exception:
                pass
        abort_active_sockets()
        self.progress_card.hide()
        self.append_log("✖ تم إلغاء النقل من الطرف الآخر.")

    def cancel_current_transfer(self):
        send_remote_cancel()
        self.cancel_transfer_event.set()
        conn = self.active_send_conn
        if conn is not None:
            try:
                close_socket_immediately(getattr(conn, "sock", None))
            except Exception:
                pass
            try:
                conn.close()
            except Exception:
                pass
        abort_active_sockets()
        self.progress_card.hide()
        self.append_log("✖ تم إلغاء النقل.")

    def on_transfer_progress(self, text, pct):
        if pct < 0:
            self.progress_card.hide()
        elif not CANCEL_TRANSFER.is_set():
            self.progress_lbl.setText(text)
            self.progress_bar.setValue(pct)
            self.progress_card.show()

    def on_file_received(self, path, name):
        self.last_received_path = path
        if name.startswith("📁") or os.path.isdir(path):
            lbl = f"آخر مجلد مستلم: {name}" if name.startswith("📁") else f"📁 آخر مجلد مستلم: {name}"
            self.recent_file_lbl.setText(lbl)
        else:
            self.recent_file_lbl.setText(f"📄 آخر ملف مستلم: {name}")
        self.recent_file_card.show()

    def open_recent_file(self):
        if self.last_received_path and os.path.exists(self.last_received_path):
            QDesktopServices.openUrl(QUrl.fromLocalFile(self.last_received_path))

    def on_text_received(self, text):
        QApplication.clipboard().setText(text)
        self.append_log(f"💬 نص مستلم (تم نسخه للحافظة):\n{text}")

    def append_log(self, msg):
        ts = datetime.now().strftime("%H:%M:%S")
        self.log_box.append(f"[{ts}] {msg}")

    def check_for_updates(self):
        self.append_log("🔄 جاري البحث عن تحديثات لبرنامج الكمبيوتر...")
        threading.Thread(target=self._check_updates_worker, daemon=True).start()

    def _check_updates_worker(self):
        try:
            url = f"https://api.github.com/repos/{GITHUB_REPO}/releases"
            req = urllib.request.Request(
                url,
                headers={"Accept": "application/vnd.github+json", "User-Agent": "LocalShare-PC"}
            )
            with urllib.request.urlopen(req, timeout=10) as resp:
                releases = json.loads(resp.read().decode("utf-8"))

            target_asset = "LocalShare.exe" if getattr(sys, "frozen", False) else "file_transfer_gui.py"
            latest_build = 0
            download_url = ""

            for rel in releases:
                tag = rel.get("tag_name", "")
                if tag.startswith("pc-build-"):
                    try:
                        bnum = int(tag.replace("pc-build-", ""))
                    except ValueError:
                        continue
                    if bnum > latest_build:
                        for asset in rel.get("assets", []):
                            if asset.get("name") == target_asset:
                                latest_build = bnum
                                download_url = asset.get("browser_download_url", "")
                                break

            if latest_build > PC_BUILD and download_url:
                self.signals.update_available.emit(latest_build, download_url)
            else:
                self.signals.update_status.emit(f"أنت تستخدم أحدث إصدار من البرنامج (البناء رقم {PC_BUILD}) ✓")
        except Exception as e:
            self.signals.update_status.emit(f"تعذر التحقق من التحديثات:\n{e}")

    def on_update_status(self, msg):
        self.append_log(f"ℹ {msg}")
        QMessageBox.information(self, "تحديث البرنامج", msg)

    def on_update_available(self, new_build, download_url):
        reply = QMessageBox.question(
            self,
            "يتوفر تحديث جديد 🎉",
            f"الإصدار الحالي: {PC_BUILD}\nالإصدار الجديد: {new_build}\n\nهل تريد تحميل التحديث وتثبيته الآن؟",
            QMessageBox.Yes | QMessageBox.No
        )
        if reply == QMessageBox.Yes:
            self.append_log(f"⬇ جاري تحميل التحديث (البناء {new_build})...")
            threading.Thread(target=self._download_and_apply_update, args=(download_url,), daemon=True).start()

    def _download_and_apply_update(self, download_url):
        try:
            req = urllib.request.Request(download_url, headers={"User-Agent": "LocalShare-PC"})
            if getattr(sys, "frozen", False):
                # تحديث نسخة Windows EXE
                exe_path = sys.executable
                new_exe = exe_path + ".new"
                with urllib.request.urlopen(req, timeout=60) as resp, open(new_exe, "wb") as out:
                    shutil.copyfileobj(resp, out)
                bat_path = os.path.join(BASE_DIR, "update_localshare.bat")
                with open(bat_path, "w", encoding="utf-8") as bat:
                    bat.write(
                        f'@echo off\n'
                        f'timeout /t 2 /nobreak > nul\n'
                        f'move /y "{new_exe}" "{exe_path}"\n'
                        f'start "" "{exe_path}"\n'
                        f'del "%~f0"\n'
                    )
                subprocess.Popen(["cmd", "/c", bat_path], creationflags=0x08000000)
                os._exit(0)
            else:
                # تحديث نسخة Linux Python
                script_path = os.path.abspath(__file__)
                tmp_path = script_path + ".new"
                with urllib.request.urlopen(req, timeout=30) as resp, open(tmp_path, "wb") as out:
                    shutil.copyfileobj(resp, out)
                os.replace(tmp_path, script_path)
                self.signals.log_message.emit("✓ تم التحديث بنجاح! جاري إعادة تشغيل البرنامج...")
                os.execv(sys.executable, [sys.executable, script_path])
        except Exception as e:
            self.signals.update_status.emit(f"فشل تحميل التحديث:\n{e}")

    def _enable_window_drop(self):
        for w in self.findChildren(QWidget):
            w.setAcceptDrops(False)
        self.setAcceptDrops(True)

    def _set_drop_banner_state(self, state):
        if not hasattr(self, "drop_banner"):
            return
        if state == "active":
            self.drop_banner.setText("🎯 أفلت الملفات أو المجلدات هنا لإرسالها الآن!")
            self.drop_banner.setStyleSheet(
                "QLabel { background-color: #064e3b; color: #ecfdf5; "
                "border: 2px dashed #34d399; border-radius: 10px; "
                "padding: 10px; font-weight: bold; }"
            )
        else:
            self.drop_banner.setText("📥 اسحب الملفات أو المجلدات وأفلتها هنا للإرسال السريع")
            self.drop_banner.setStyleSheet(
                "QLabel { background-color: #0f172a; color: #94a3b8; "
                "border: 2px dashed #334155; border-radius: 10px; "
                "padding: 8px; font-weight: bold; }"
            )

    def _get_online_peers(self):
        candidates = []
        raw = None
        for attr in ("peers", "devices", "discovered_peers", "peer_map"):
            val = getattr(self, attr, None)
            if isinstance(val, dict):
                raw = val
                break
        if raw is None:
            for attr in ("peers", "devices", "discovered_peers", "peer_map"):
                val = globals().get(attr)
                if isinstance(val, dict):
                    raw = val
                    break
        if isinstance(raw, dict):
            for v in list(raw.values()):
                if isinstance(v, dict) and v.get("ip") and v.get("port"):
                    candidates.append(v)
                elif isinstance(v, (list, tuple)) and v and isinstance(v[0], dict) and v[0].get("ip"):
                    candidates.append(v[0])
        return candidates

    def dragEnterEvent(self, event):
        md = event.mimeData()
        if md.hasUrls() and any(u.isLocalFile() for u in md.urls()):
            self._set_drop_banner_state("active")
            event.acceptProposedAction()
        else:
            event.ignore()

    def dragMoveEvent(self, event):
        md = event.mimeData()
        if md.hasUrls() and any(u.isLocalFile() for u in md.urls()):
            event.acceptProposedAction()
        else:
            event.ignore()

    def dragLeaveEvent(self, event):
        self._set_drop_banner_state("idle")
        event.accept()

    def dropEvent(self, event):
        self._set_drop_banner_state("idle")
        md = event.mimeData()
        if not md.hasUrls():
            event.ignore()
            return
        items = []
        for u in md.urls():
            if not u.isLocalFile():
                continue
            path = u.toLocalFile()
            if os.path.isfile(path) or os.path.isdir(path):
                if path not in items:
                    items.append(path)
        event.acceptProposedAction()
        if not items:
            return
        QTimer.singleShot(0, lambda f=list(items): self.send_dropped_files(f))

    def send_dropped_files(self, files):
        if getattr(self, "active_send_conn", None) is not None:
            self.append_log("⚠ يوجد إرسال جارٍ بالفعل — انتظر اكتماله أو اضغط إلغاء.")
            return
        online = self._get_online_peers()
        if not online:
            self.append_log("⚠ لا توجد أجهزة متصلة حالياً لاستقبال الملفات المسحوبة.")
            QMessageBox.information(self, "السحب والإفلات", "لا توجد أجهزة متصلة حالياً على الشبكة.")
            return
        if len(online) == 1:
            peer = online[0]
        else:
            labels = []
            for p_item in online:
                lock = " 🔒" if p_item.get("pin_required") else ""
                labels.append(f"{p_item.get('name', 'جهاز')}{lock} ({p_item.get('ip', '')})")
            chosen, ok = QInputDialog.getItem(
                self,
                "إرسال الملفات المسحوبة",
                f"اختر الجهاز لإرسال {len(files)} عنصر (ملفات/مجلدات) إليه:",
                labels,
                0,
                False,
            )
            if not ok:
                return
            peer = online[labels.index(chosen)]

        pin = ""
        if peer.get("pin_required"):
            pin_cache = getattr(self, "peer_pins", None)
            if isinstance(pin_cache, dict) and peer.get("id") in pin_cache:
                pin = pin_cache[peer["id"]]
            else:
                val, ok = QInputDialog.getText(
                    self,
                    "رمز PIN مطلوب",
                    f"أدخل رمز PIN لجهاز {peer.get('name', 'الجهاز')}:",
                    QLineEdit.Password,
                )
                if not ok or not val.strip():
                    return
                pin = val.strip()
                if isinstance(pin_cache, dict) and peer.get("id"):
                    pin_cache[peer["id"]] = pin

        self.append_log(f"📥 تم تجهيز {len(files)} عنصر — جاري الإرسال إلى {peer.get('name', 'جهاز')}...")
        threading.Thread(target=self._send_files_worker, args=(peer, files, pin), daemon=True).start()

    def pick_and_send_folder(self):
        folder = QFileDialog.getExistingDirectory(self, "اختر مجلداً لإرساله")
        if folder:
            self.send_dropped_files([folder])

    def closeEvent(self, event):
        self.stop_server()
        event.accept()


if __name__ == "__main__":
    app = QApplication(sys.argv)
    app.setFont(QFont("Noto Sans Arabic", 10))
    window = FileTransferWindow()
    window.show()
    sys.exit(app.exec())
