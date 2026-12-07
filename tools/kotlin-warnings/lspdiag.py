#!/usr/bin/env python3
"""
列出 VSCode 的 Kotlin 插件（JetBrains 的 Kotlin LSP）报的警告，也就是「问题」面板里的那些。

    python3 tools/kotlin-warnings/lspdiag.py                    查仓库里全部 .kt 和 .kts
    python3 tools/kotlin-warnings/lspdiag.py 路径 [路径 ...]      只查这些文件（给目录就取目录里的）
    python3 tools/kotlin-warnings/lspdiag.py --json 诊断.json     另存一份原始结果

退出码：没有警告 0，有警告 1，跑不起来或者没查完 2。

命令行编译（`./gradlew :app:compileDebugKotlin`）只报编译器层面的警告，「问题」面板里的
检查项大多只在插件里有，所以编译干净不代表面板干净。

做法是作为多一个客户端，连到插件已经在跑的语言服务上：VSCode 开着这个仓库时它在后台常驻，
socket 路径从它的进程参数里取，所以要先在 VSCode 里打开这个仓库。每个文件按「打开」报给它，
收它推回来的诊断。只读：不改文件，不发 shutdown/exit，语言服务要改文件的请求一律拒绝。
打开过的文件不主动关（编辑器里可能正开着同一个文件），断开连接就够了。
每连一次，语言服务会自己重新同步一遍项目，一秒左右。只用系统自带的 Python，没有第三方依赖。
"""

import argparse
import json
import os
import pathlib
import queue
import socket
import subprocess
import sys
import threading
import time

ROOT = pathlib.Path(__file__).resolve().parents[2]
SUFFIXES = (".kt", ".kts")
# 全部报完之后这么久没有新消息，就当诊断都到了；项目刚同步完的那一下可能要等几秒
QUIET_SECONDS = 3.0
FIRST_PUBLISH_TIMEOUT = 60.0
# 还有的文件一直没收到诊断、又这么久没有任何消息，就不再等了
STALL_SECONDS = 20.0
# 全部收到之后最多再等这么久：同步项目的那一下它可能话很多，安静不下来也不能一直陪它等
SETTLE_SECONDS = 15.0
SEVERITY = {1: "错误", 2: "警告", 3: "信息", 4: "提示"}
EXIT_CLEAN, EXIT_DIAGNOSTICS, EXIT_INCOMPLETE = 0, 1, 2


class LspError(Exception):
    """语言服务连不上，或者中途断开"""


def display(path: pathlib.Path) -> str:
    try:
        return str(path.relative_to(ROOT))
    except ValueError:
        return str(path)


def _walk(directory: pathlib.Path):
    # 隐藏目录和 build 目录不进：构建产物和缓存都在里面，
    # nix develop 还会把整个仓库原样复制一份到 .direnv/ 下面
    for entry in sorted(directory.iterdir()):
        if entry.is_dir():
            if not entry.name.startswith(".") and entry.name != "build":
                yield from _walk(entry)
        elif entry.suffix in SUFFIXES:
            yield entry


def collect_files(paths) -> list:
    """给了路径就只查这些（给目录就取目录里的）；一个都不给就扫整个仓库，跳过构建产物和缓存目录"""
    if not paths:
        return sorted(_walk(ROOT))
    files = set()
    for raw in paths:
        path = pathlib.Path(raw).expanduser().resolve()
        if path.is_dir():
            files.update(_walk(path))
        elif path.is_file():
            files.add(path)
        else:
            raise LspError(f"找不到 {raw}")
    return sorted(files)


def last_imported_project(system_path):
    """语言服务每连上一个客户端就同步一遍它服务的仓库，日志里最近一次同步的就是；读不到返回 None"""
    if not system_path:
        return None
    log = pathlib.Path(system_path) / "system" / "log" / "intellij-server.log"
    try:
        text = log.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    marker = "Importing Gradle project from: "
    at = text.rfind(marker)
    if at < 0:
        return None
    return text[at + len(marker):].splitlines()[0].strip() or None


def running_servers() -> list:
    """在跑的语言服务，每项是 (socket 路径, 数据目录)。VSCode 开着 Kotlin 项目时它常驻"""
    out = subprocess.run(["ps", "-axo", "command"], capture_output=True, text=True, check=False).stdout
    servers = []
    for line in out.splitlines():
        executable, _, arguments = line.partition(" ")
        # 拉它起来的 lsp-router 的命令行里也有 intellij-server 这个词，但它不是语言服务本身
        if executable.rsplit("/", 1)[-1] != "intellij-server":
            continue

        def arg(name):
            return arguments.split(name, 1)[1].split(" ", 1)[0].strip() if name in arguments else None

        # 没有 --unix-socket 的进程连不上，别让它参与挑选（否则 connect(None) 会抛 TypeError）
        sock = arg("--unix-socket ")
        if sock:
            servers.append((sock, arg("--system-path ")))
    return servers


def pick_socket():
    """找出属于这个仓库的语言服务的 socket；同时开着几个仓库时靠日志认，认不出就用第一个"""
    servers = running_servers()
    if not servers:
        raise LspError("插件的语言服务没在跑：先在 VSCode 里打开这个仓库，等它同步完再跑")
    for sock, system_path in servers:
        project = last_imported_project(system_path)
        if project and pathlib.Path(project).resolve() == ROOT:
            return sock
    if len(servers) > 1:
        print("注意：有多个语言服务在跑，认不出哪个属于这个仓库，先连第一个", file=sys.stderr)
    return servers[0][0]


class Lsp:
    """只够用的 LSP 客户端：往 socket 里发 JSON-RPC，后台线程收，主线程里 pump() 一条条取"""

    def __init__(self, sock_path: str):
        try:
            self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            self.sock.connect(sock_path)
        except (OSError, TypeError) as exc:
            raise LspError(f"连不上语言服务 {sock_path}：{exc}") from exc
        self.buffer = bytearray()
        self.incoming = queue.Queue()
        self.next_id = 1
        self.diagnostics = {}  # 文件的 URI -> 语言服务最近一次推回来的 publishDiagnostics
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        while True:
            try:
                chunk = self.sock.recv(1 << 16)
            except OSError:
                break
            if not chunk:
                self.incoming.put(None)
                return
            self.buffer.extend(chunk)
            while True:
                head_end = self.buffer.find(b"\r\n\r\n")
                if head_end < 0:
                    break
                head = self.buffer[:head_end].decode("utf-8", "replace")
                length = None
                for line in head.split("\r\n"):
                    if line.lower().startswith("content-length:"):
                        length = int(line.split(":", 1)[1])
                if length is None or len(self.buffer) < head_end + 4 + length:
                    break
                body = bytes(self.buffer[head_end + 4:head_end + 4 + length])
                del self.buffer[:head_end + 4 + length]
                try:
                    self.incoming.put(json.loads(body.decode("utf-8")))
                except ValueError:
                    pass

    def send(self, message: dict):
        data = json.dumps(message).encode("utf-8")
        try:
            self.sock.sendall(b"Content-Length: %d\r\n\r\n" % len(data) + data)
        except OSError as exc:
            raise LspError(f"往语言服务写数据失败：{exc}") from exc

    def notify(self, method: str, params: dict):
        self.send({"jsonrpc": "2.0", "method": method, "params": params})

    def request(self, method: str, params: dict, timeout: float) -> dict:
        request_id = self.next_id
        self.next_id += 1
        self.send({"jsonrpc": "2.0", "id": request_id, "method": method, "params": params})
        deadline = time.time() + timeout
        while time.time() < deadline:
            message = self.pump(max(0.1, deadline - time.time()))
            if message is not None and message.get("id") == request_id and "method" not in message:
                if "error" in message:
                    raise LspError(f"语言服务拒绝了 {method}：{message['error']}")
                return message.get("result") or {}
        raise LspError(f"语言服务没有回应 {method}")

    def pump(self, timeout: float):
        """取一条消息并处理掉，等不到返回 None"""
        try:
            message = self.incoming.get(timeout=timeout)
        except queue.Empty:
            return None
        if message is None:
            raise LspError("语言服务断开了连接")
        if "id" in message and "method" in message:  # 语言服务反过来问客户端
            method = message["method"]
            params = message.get("params") or {}
            result = None
            if method == "workspace/configuration":
                result = [None] * len(params.get("items", []))
            elif method == "workspace/applyEdit":
                result = {"applied": False}  # 只查不改：让它改文件的请求一律不执行
            self.send({"jsonrpc": "2.0", "id": message["id"], "result": result})
        elif message.get("method") == "textDocument/publishDiagnostics":
            params = message["params"]
            self.diagnostics[params["uri"]] = params
        return message

    def close(self):
        self.sock.close()


def connect(sock_path: str) -> Lsp:
    lsp = Lsp(sock_path)
    lsp.request("initialize", {
        "processId": os.getpid(),
        "rootUri": ROOT.as_uri(),
        "clientInfo": {"name": "zentv-lspdiag", "version": "1.0"},
        "capabilities": {
            "workspace": {
                "applyEdit": False,
                "configuration": True,
                "workspaceFolders": True,
            },
            "textDocument": {
                "publishDiagnostics": {"relatedInformation": True, "codeDescriptionSupport": True},
            },
        },
        "workspaceFolders": [{"uri": ROOT.as_uri(), "name": ROOT.name}],
    }, timeout=FIRST_PUBLISH_TIMEOUT)
    lsp.notify("initialized", {})
    return lsp


def scan(lsp: Lsp, files: list):
    """把文件逐个报「打开」，等语言服务把诊断都推过来"""
    for path in files:
        lsp.diagnostics.pop(path.as_uri(), None)
    for path in files:
        lsp.notify("textDocument/didOpen", {"textDocument": {
            "uri": path.as_uri(),
            "languageId": "kotlin",
            "version": 1,
            "text": path.read_text(encoding="utf-8"),
        }})
    started = last_message = time.time()
    all_received = None
    deadline = started + FIRST_PUBLISH_TIMEOUT + len(files) * 5
    while time.time() < deadline:
        if lsp.pump(1.0) is not None:
            last_message = time.time()
        waiting = sum(1 for path in files if path.as_uri() not in lsp.diagnostics)
        quiet_for = time.time() - last_message
        if not waiting:
            if all_received is None:
                all_received = time.time()
            # 都收到了，再安静一会儿：同一个文件常常先报一版、项目同步完再报一版
            if quiet_for >= QUIET_SECONDS or time.time() - all_received >= SETTLE_SECONDS:
                break
        elif quiet_for >= STALL_SECONDS:
            break
    return time.time() - started


def report(lsp: Lsp, files: list):
    """按文件列出诊断，返回 (条数, 没收到诊断的文件)"""
    total = 0
    missing = []
    for path in files:
        items = lsp.diagnostics.get(path.as_uri(), {}).get("diagnostics")
        if items is None:
            missing.append(path)
            continue
        if not items:
            continue
        print(display(path))
        for item in sorted(items, key=lambda i: (i["range"]["start"]["line"], i["range"]["start"]["character"])):
            start = item["range"]["start"]
            severity = SEVERITY.get(item.get("severity"), item.get("severity"))
            print(f"  {severity} {start['line'] + 1}:{start['character'] + 1}  {item.get('code', '')}  {item.get('message', '')}")
            total += 1
    return total, missing


def main() -> int:
    parser = argparse.ArgumentParser(description="问 VSCode 的 Kotlin 插件每个 Kotlin 文件各有什么警告")
    parser.add_argument("paths", nargs="*", help="只查这些文件；不给就查仓库里全部 .kt 和 .kts")
    parser.add_argument("--json", metavar="文件", help="把原始诊断另存一份")
    args = parser.parse_args()

    try:
        files = collect_files(args.paths)
        if not files:
            print("没有找到 Kotlin 文件")
            return EXIT_INCOMPLETE
        lsp = connect(pick_socket())
    except LspError as exc:
        print(exc, file=sys.stderr)
        return EXIT_INCOMPLETE

    try:
        seconds = scan(lsp, files)
        total, missing = report(lsp, files)
        if args.json:
            with open(args.json, "w", encoding="utf-8") as handle:
                json.dump(
                    {display(path): lsp.diagnostics.get(path.as_uri(), {}).get("diagnostics") for path in files},
                    handle, ensure_ascii=False, indent=1,
                )
    except (LspError, OSError) as exc:
        # 中途断连/写文件失败要算「没查完」（2），别让 Python 的默认退出码 1 被当成「有警告」
        print(exc, file=sys.stderr)
        return EXIT_INCOMPLETE
    finally:
        lsp.close()

    print(f"共 {len(files)} 个文件，{total} 条诊断，用时 {seconds:.0f} 秒。")
    if missing:
        print("这些文件没收到诊断，语言服务可能还没分析完，隔一会儿重跑：")
        for path in missing:
            print(f"  {display(path)}")
    if total:
        return EXIT_DIAGNOSTICS
    return EXIT_INCOMPLETE if missing else EXIT_CLEAN


if __name__ == "__main__":
    sys.exit(main())
