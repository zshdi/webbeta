"""Modern Python ``self.net`` compatibility layer.

Implements the FongMi/TV v2 net contract on top of plain ``requests`` so no new
Java bridge classes are needed. Used by spiders written in the new class style
(``class Spider(BaseSpider)`` with ``self.net.req/json/cached/...``).
"""
import json
import time
from concurrent.futures import ThreadPoolExecutor

import requests

from compat.storage import Cache, Local, encode


def unsupported(name):
    raise NotImplementedError("当前兼容层尚不支持 " + name)


def _bool_options(options):
    return {} if options is None else options


def _content(response, buffer):
    if buffer == 3:
        return response.content
    if buffer == 1:
        return list(response.content)
    if buffer == 2:
        import base64
        return base64.b64encode(response.content).decode("ascii")
    return response.text


class SocketAdapter:
    """WebSocket handle returned by ``net.connect`` / ``net.ws``."""
    def __init__(self, ws):
        self._ws = ws
        self._listeners = []

    def send(self, data):
        if isinstance(data, (bytes, bytearray)):
            self._ws.send_binary(bytes(data))
        else:
            self._ws.send(str(data))

    def close(self):
        try:
            self._ws.close()
        except Exception:
            pass

    def cancel(self):
        self.close()

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


class StreamAdapter:
    """Reader returned by ``net.openStream``."""
    def __init__(self, response):
        self._response = response
        self.code = response.status_code
        self.headers = dict(response.headers)
        self._iterator = response.iter_content(chunk_size=65536)
        self._buffer = b""
        self._closed = False

    def read(self, size=65536):
        if self._closed:
            return None
        size = max(1, min(size, 1048576))
        while len(self._buffer) < size:
            try:
                chunk = next(self._iterator)
            except StopIteration:
                break
            if chunk:
                self._buffer += chunk
        if not self._buffer:
            return None
        data, self._buffer = self._buffer[:size], self._buffer[size:]
        return data

    def close(self):
        if self._closed:
            return
        self._closed = True
        try:
            self._response.close()
        except Exception:
            pass

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


class Net:
    def __init__(self, site_key="", session_id=""):
        self._site_key = str(site_key or "")
        self._id = session_id
        self._closed = False
        self._children = []
        self._session = None
        self._cache = Cache(None if session_id else Local(self._site_key, "_pyttl"))

    # --- lifecycle ---
    def _active(self):
        if self._closed:
            raise RuntimeError("Network session is closed")

    def session(self):
        self._active()
        if self._id:
            raise RuntimeError("Nested sessions are unsupported")
        child = Net(self._site_key, "session-" + str(time.time_ns()))
        self._children.append(child)
        return child

    def close(self):
        if self._closed:
            return
        self._closed = True
        for child in self._children:
            child.close()
        if self._session is not None:
            try:
                self._session.close()
            except Exception:
                pass
        self._cache.close()

    def __enter__(self):
        self._active()
        return self

    def __exit__(self, *args):
        self.close()

    # --- http ---
    def _request(self, method, url, options):
        options = _bool_options(options)
        if not isinstance(options, dict):
            raise TypeError("Request options require a dict")
        buffer = options.get("buffer", 0)
        if isinstance(buffer, bool) or not isinstance(buffer, int) or buffer < 0 or buffer > 3:
            raise ValueError("buffer must be 0..3")
        settings = dict(options)
        settings.pop("buffer", None)
        params = settings.pop("params", None)
        headers = settings.pop("headers", None)
        cookies = settings.pop("cookies", None)
        timeout = settings.pop("timeout", 10000)
        if isinstance(timeout, (int, float)):
            timeout = timeout / 1000.0
        allow_redirects = settings.pop("redirect", 1) != 0
        post_type = settings.pop("postType", "json")
        data = settings.pop("data", None)
        body = settings.pop("body", None)
        # rest (settings) may hold cookie/user-agent flags; ignore unknown keys quietly.
        kwargs = {"headers": headers, "params": params, "cookies": cookies,
                  "timeout": timeout, "allow_redirects": allow_redirects}
        if method == "GET":
            response = self._client().get(url, **kwargs)
        else:
            if body is not None:
                kwargs["data"] = bytes(body) if isinstance(body, (list, tuple, bytearray)) else body
            elif data is not None:
                if post_type == "form" or post_type == "form-data":
                    kwargs["data"] = data
                else:
                    kwargs["json"] = data
            response = self._client().request(method, url, **kwargs)
        return response, buffer

    def _client(self):
        if self._session is None:
            self._session = requests.Session()
        return self._session

    def req(self, url, options=None):
        self._active()
        options = _bool_options(options)
        buffer = options.get("buffer", 0) if isinstance(options, dict) else 0
        try:
            method = str(options.get("method", "GET")).upper() if isinstance(options, dict) else "GET"
            response, buffer = self._request(method, url, options)
            return {"error": "", "code": response.status_code,
                    "headers": dict(response.headers), "content": _content(response, buffer)}
        except Exception as error:
            return {"error": str(error), "code": 0, "headers": {}, "content": ""}

    def json(self, url, options=None):
        options = _bool_options(options)
        if options and options.get("buffer"):
            raise ValueError("JSON requests require text content")
        result = self.req(url, options)
        if result.get("error"):
            raise RuntimeError(result["error"])
        if not 200 <= result["code"] < 300:
            raise RuntimeError("HTTP " + str(result["code"]))
        content = result["content"]
        if isinstance(content, bytes):
            content = content.decode("utf-8", "replace")
        return json.loads(content)

    def sleep(self, ms):
        self._active()
        if isinstance(ms, bool) or not isinstance(ms, int) or ms < 0:
            raise ValueError("Invalid sleep duration")
        time.sleep(ms / 1000.0)
        self._active()

    def map(self, items, mapper, limit=4):
        self._active()
        if not isinstance(items, (list, tuple)) or not callable(mapper) \
                or isinstance(limit, bool) or not isinstance(limit, int) or limit < 1:
            raise TypeError("Invalid map options")
        if not items:
            return []
        with ThreadPoolExecutor(max_workers=min(limit, len(items))) as pool:
            futures = [pool.submit(mapper, item, index) for index, item in enumerate(items)]
            return [future.result() for future in futures]

    def batch(self, requests_, limit=4):
        return self.map(requests_, lambda item, index: self.req(item["url"], item.get("options")), limit)

    # --- cookies / ua ---
    @staticmethod
    def _cookie_host(url):
        try:
            from urllib.parse import urlsplit
            return (urlsplit(str(url)).hostname or "").lower()
        except Exception:
            return ""
    def getCookie(self, url):
        self._active()
        host = self._cookie_host(url)
        jar = self._client().cookies
        if not host:
            return jar.get_dict()
        # requests 的 cookie jar 已按 domain/path 管理，用域名过滤，避免把其它站点
        # 的 cookie 串给当前请求（新版脚本依赖 net.getCookie(url) 的域隔离语义）。
        result = {}
        try:
            for cookie in jar:
                domain = (cookie.domain or "").lstrip(".").lower()
                if domain and (domain == host or host.endswith("." + domain)):
                    result[cookie.name] = cookie.value
        except Exception:
            return jar.get_dict()
        return result
    def setCookie(self, url, cookie):
        self._active()
        host = self._cookie_host(url)
        if not host:
            return
        try:
            from http.cookies import SimpleCookie
            jar = SimpleCookie()
            jar.load(cookie)
            for key, morsel in jar.items():
                domain = morsel.get("domain") or host
                self._client().cookies.set(key, morsel.value, domain=domain,
                                           path=morsel.get("path") or "/")
        except Exception:
            pass

    def getUserAgent(self):
        try:
            from android.webkit import WebSettings
            from com.chaquo.python import Python
            return str(WebSettings.getDefaultUserAgent(Python.getPlatform().getApplication()))
        except Exception:
            return "Mozilla/5.0"

    # --- cache (delegated) ---
    def cached(self, key, options, loader):
        self._active()
        return self._cache.cached(key, options, loader)

    def cachedText(self, key, options, loader):
        return encode(self.cached(key, options, loader))

    def refresh(self, key, options, loader):
        self._active()
        self._cache.refresh(key, options, loader)

    def peek(self, key):
        self._active()
        return self._cache.peek(key)

    def clearCache(self, key=None):
        self._active()
        self._cache.clearCache(key)

    # --- websocket / stream ---
    def ws(self, url, options=None):
        """Single WebSocket exchange: connect, send one message, read one reply, close.

        Returns a dict like req: {"error", "code" (101 on success), "content"}.
        """
        self._active()
        options = _bool_options(options) or {}
        try:
            import websocket  # websocket-client
        except ImportError:
            return {"error": "缺少 websocket-client", "code": 0, "content": ""}
        headers = options.get("headers")
        timeout = options.get("timeout", 10000)
        if isinstance(timeout, (int, float)):
            timeout = timeout / 1000.0
        try:
            ws = websocket.create_connection(
                url, header=[f"{k}: {v}" for k, v in (headers or {}).items()], timeout=timeout)
            try:
                data = options.get("data")
                if data is not None:
                    payload = encode(data) if not isinstance(data, (str, bytes)) else data
                    ws.send(payload)
                reply = ws.recv()
                return {"error": "", "code": 101,
                        "content": reply.decode("utf-8", "replace") if isinstance(reply, bytes) else reply}
            finally:
                ws.close()
        except Exception as error:
            return {"error": str(error), "code": 0, "content": ""}

    def connect(self, url, options=None, listener=None):
        """Persistent WebSocket. Returns a socket handle; listener(socket, event)."""
        self._active()
        return self._websocket(url, options, listener)

    def _websocket(self, url, options, listener):
        try:
            import websocket  # websocket-client
        except ImportError:
            unsupported("net.connect (缺少 websocket-client)")
        options = _bool_options(options) or {}
        headers = options.get("headers")
        timeout = options.get("timeout", 10000)
        if isinstance(timeout, (int, float)):
            timeout = timeout / 1000.0
        ws = websocket.create_connection(
            url, header=[f"{k}: {v}" for k, v in (headers or {}).items()], timeout=timeout)
        adapter = SocketAdapter(ws)
        if callable(listener):
            from threading import Thread

            def pump():
                try:
                    listener(adapter, {"type": "open", "binary": False, "content": ""})
                except Exception:
                    pass
                while True:
                    try:
                        message = ws.recv()
                        if not message and message != b"":
                            break
                        binary = isinstance(message, bytes)
                        listener(adapter, {"type": "message", "binary": binary,
                                           "content": message})
                    except Exception:
                        try:
                            listener(adapter, {"type": "close", "binary": False, "content": ""})
                        except Exception:
                            pass
                        break
            thread = Thread(target=pump, daemon=True)
            thread.start()
            adapter._thread = thread
        return adapter

    def openStream(self, url, options=None):
        self._active()
        try:
            response = self._client().get(url, stream=True, timeout=30,
                                          headers=(options or {}).get("headers"))
        except Exception as error:
            raise RuntimeError(str(error))
        return StreamAdapter(response)

    def stream(self, source, options=None):
        self._active()
        if isinstance(source, str):
            reader = self.openStream(source, options)
            return {"code": 200, "headers": dict(reader._response.headers),
                    "contentType": reader._response.headers.get("Content-Type", "application/octet-stream"),
                    "stream": reader}
        raise unsupported("net.stream(generator)")

    def download(self, *args):
        return unsupported("net.download")


class Script:
    def eval(self, *args):
        return unsupported("js.eval 的独立受限执行环境")


class Wasm:
    def compile(self, *args):
        return unsupported("wasm")
