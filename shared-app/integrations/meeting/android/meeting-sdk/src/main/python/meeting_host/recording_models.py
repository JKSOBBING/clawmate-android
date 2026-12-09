"""Download and import the pinned offline voice models used by Recording Analysis."""

import hashlib
import json
import re
import threading
import time
import urllib.request
from urllib.parse import urlsplit, urlunsplit


USER_AGENT = "ClawMate/1.0 (HarmonyOS; recording models)"
CHUNK_SIZE = 1024 * 1024


def normalize_source(value):
    if not isinstance(value, str):
        raise ValueError("请填写完整的 HTTP 或 HTTPS 模型目录地址")
    url = value.strip()
    if len(url) > 2048 or re.search(r"[\s\\?#]", url):
        raise ValueError("请填写模型目录地址，不要包含查询参数或页面锚点")
    try:
        parsed = urlsplit(url)
        port = parsed.port
        if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username is not None:
            raise ValueError
        host = parsed.hostname.encode("idna").decode("ascii")
    except (ValueError, UnicodeError):
        raise ValueError("请填写完整的 HTTP 或 HTTPS 模型目录地址") from None
    path = parsed.path.rstrip("/")
    if host in ("modelscope.cn", "www.modelscope.cn") and re.fullmatch(r"/models/[^/]+/[^/]+(?:/files)?", path):
        path = path.removesuffix("/files") + "/resolve/master"
    origin = f"[{host}]" if ":" in host else host
    if port is not None and port != (443 if parsed.scheme == "https" else 80):
        origin += f":{port}"
    return urlunsplit((parsed.scheme, origin, path, "", ""))


class RecordingModels:
    def __init__(self, root, directory, manifest, operation_lock):
        self.directory = directory
        self.source_path = root / "recording-model-source.json"
        self.default_source = manifest["base_url"]
        self.files = manifest["files"]
        self.total_bytes = sum(item["bytes"] for item in self.files)
        self.operation_lock = operation_lock
        self.source_lock = threading.Lock()
        self.cancelled = threading.Event()
        self.progress = {"state": "idle", "message": "", "prepared_bytes": 0, "percent": 0}

    def source(self):
        try:
            return normalize_source(json.loads(self.source_path.read_text("utf-8")).get("base_url"))
        except (OSError, ValueError, AttributeError):
            return self.default_source

    def save_source(self, value):
        source = normalize_source(value)
        with self.source_lock:
            temporary = self.source_path.with_suffix(".tmp")
            try:
                temporary.write_text(json.dumps({"base_url": source}), "utf-8")
                temporary.replace(self.source_path)
            finally:
                temporary.unlink(missing_ok=True)
        return source

    def status(self):
        def ready(item):
            path = self.directory / item["path"]
            try:
                return (path.is_file() and path.stat().st_size == item["bytes"]
                        and self.receipt(path).read_text("ascii") == item["sha256"])
            except (OSError, UnicodeError):
                return False

        return dict(self.progress, base_url=self.source(), default_base_url=self.default_source,
                    ready_count=sum(ready(item) for item in self.files), file_count=len(self.files),
                    total_bytes=self.total_bytes)

    @staticmethod
    def receipt(path):
        return path.with_name(path.name + ".recording-sha256")

    def attest(self, path, digest):
        receipt = self.receipt(path)
        temporary = receipt.with_suffix(".recording-check")
        try:
            temporary.write_text(digest, "ascii")
            temporary.replace(receipt)
        finally:
            temporary.unlink(missing_ok=True)

    def begin(self, state, message):
        if not self.operation_lock.acquire(blocking=False):
            raise ValueError("另一项模型准备尚未结束，请稍后重试")
        self.cancelled.clear()
        self.progress = {"state": state, "message": message, "prepared_bytes": 0, "percent": 0}

    def cancel(self):
        if self.progress["state"] == "downloading":
            self.cancelled.set()

    def check_cancelled(self):
        if self.cancelled.is_set():
            raise InterruptedError("已停止模型准备")

    def publish(self, message, written, finished=False):
        self.progress = dict(self.progress, message=message, prepared_bytes=written,
                             percent=100 if finished else min(99, written * 100 // self.total_bytes))

    def digest(self, path):
        h = hashlib.sha256()
        with path.open("rb") as source:
            while chunk := source.read(CHUNK_SIZE):
                self.check_cancelled()
                h.update(chunk)
        return h.hexdigest()

    def prepare(self, source):
        completed = 0
        try:
            for item in self.files:
                self.check_cancelled()
                target = self.directory / item["path"]
                label, expected = item["label"], item["bytes"]
                self.publish("正在检查 · " + label, completed)
                if not (target.is_file() and target.stat().st_size == expected and self.digest(target) == item["sha256"]):
                    self.receipt(target).unlink(missing_ok=True)
                    self.fetch(source, item, target, completed)
                self.attest(target, item["sha256"])
                completed += expected
                self.publish("已校验 · " + label, completed)
            self.check_cancelled()
            self.publish("离线语音模型已就绪", completed, finished=True)
            self.progress = dict(self.progress, state="ready")
        except InterruptedError as error:
            self.progress = dict(self.progress, state="cancelled", message=str(error))
        except Exception as error:
            self.progress = dict(self.progress, state="failed", message=str(error))
        finally:
            self.operation_lock.release()

    def fetch(self, source, item, target, completed):
        target.parent.mkdir(parents=True, exist_ok=True)
        temporary = target.with_name(target.name + ".recording-part")
        self.publish("正在连接 · " + item["label"], completed)
        request = urllib.request.Request(source + "/" + item["name"],
                                         headers={"User-Agent": USER_AGENT, "Accept": "*/*"})
        try:
            size = 0
            digest = hashlib.sha256()
            deadline = time.monotonic() + 600
            with urllib.request.urlopen(request, timeout=20) as response, temporary.open("wb") as output:
                while chunk := response.read(CHUNK_SIZE):
                    self.check_cancelled()
                    if time.monotonic() > deadline:
                        raise ValueError("下载超时，可重试或导入模型文件")
                    size += len(chunk)
                    if size > item["bytes"]:
                        raise ValueError("文件大小不正确")
                    digest.update(chunk)
                    output.write(chunk)
                    self.publish("正在下载 · " + item["label"], completed + size)
            self.check_cancelled()
            if size != item["bytes"] or digest.hexdigest() != item["sha256"]:
                raise ValueError("文件校验失败，请重新下载")
            temporary.replace(target)
        except (OSError, ValueError) as error:
            self.check_cancelled()
            raise ValueError(item["label"] + "：" + str(error)) from error
        finally:
            temporary.unlink(missing_ok=True)

    def import_files(self, paths):
        self.begin("importing", "校验并导入模型文件")
        try:
            verified = {}
            for path in paths:
                size = path.stat().st_size
                eligible = [item for item in self.files if item["bytes"] == size]
                digest = self.digest(path) if eligible else ""
                item = next((item for item in eligible if digest == item["sha256"]), None)
                if item is None:
                    raise ValueError("文件不属于本页支持的 SenseVoice 模型组合")
                verified[item["path"]] = (path, digest)
            for relative, (path, digest) in verified.items():
                target = self.directory / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                path.replace(target)
                self.attest(target, digest)
            self.progress = dict(self.progress, state="idle", message=f"已导入 {len(verified)} 个模型文件")
        except (OSError, ValueError) as error:
            self.progress = dict(self.progress, state="failed", message=str(error))
            raise
        finally:
            self.operation_lock.release()
