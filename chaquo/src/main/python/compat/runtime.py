"""Attach modern v2 resources to a spider instance and bridge results.

The legacy dispatcher (app.py -> Spider.java) stays unchanged; this module only
injects ``self.net/local/js/dialog`` into new-style spiders and normalises the
modern ``proxy(params)`` list result into the shape Java's proxy() expects.
"""
import inspect
import json
from urllib.parse import urlencode

from compat.net import Net, Script, Wasm, unsupported
from compat.storage import Local, encode

_MARK = "_compat_attached"


def _site_key(spider):
    return str(getattr(spider, "siteKey", "") or "")


def attach(spider):
    """Inject v2 resources. Idempotent, and never overwrites legacy attributes."""
    if getattr(spider, _MARK, False):
        return spider
    key = _site_key(spider)
    net = Net(key)
    local = Local(key)
    js = Script()
    wasm = Wasm()
    injected = []
    for name, value in (("net", net), ("local", local), ("js", js), ("wasm", wasm)):
        if not hasattr(spider, name):
            setattr(spider, name, value)
            injected.append(name)
    # dialog: v2 signature self.dialog(options, callback); callback optional.
    if not hasattr(spider, "dialog"):
        setattr(spider, "dialog", lambda options, callback=None: unsupported("dialog 交互回调桥接"))
        injected.append("dialog")
    # proxyUrl / danmakuUrl / link / page are provided by base.Spider v2; inject
    # lightweight fallbacks only when the spider did not inherit them.
    if not hasattr(spider, "proxyUrl"):
        setattr(spider, "proxyUrl", lambda params=None, local=True: _proxy_url(key, params, local))
        injected.append("proxyUrl")
    setattr(spider, _MARK, True)
    spider._compat_injected = injected
    spider._compat_net = net
    return spider


def detach(spider):
    """Release resources owned by the compat layer (called from app.destroy)."""
    net = getattr(spider, "_compat_net", None)
    if net is not None:
        net.close()
    for name in getattr(spider, "_compat_injected", []):
        try:
            delattr(spider, name)
        except Exception:
            pass
    try:
        delattr(spider, _MARK)
    except Exception:
        pass


def _proxy_url(site_key, params=None, local=True):
    try:
        from com.github.catvod import Proxy
        base = str(Proxy.getUrl(bool(local)))
    except Exception:
        base = "http://127.0.0.1:7979/py"
    params = {} if params is None else params
    if not isinstance(params, dict):
        raise TypeError("Proxy parameters require a dict")
    query = {"do": "py", "siteKey": site_key}
    for key, value in params.items():
        if key in ("do", "siteKey"):
            raise ValueError("Reserved proxy parameter")
        if not isinstance(key, str) or not isinstance(value, str):
            raise TypeError("Proxy values must be strings")
        query[key] = value
    return base + "?" + urlencode(query)


def sync_result(value):
    if inspect.isawaitable(value):
        if inspect.iscoroutine(value):
            value.close()
        raise TypeError("Python crawler entry must be synchronous")
    return value


def encode_result(value):
    value = sync_result(value)
    if isinstance(value, str):
        return value
    return encode(value)


def proxy_result(spider, params):
    """Call the spider's proxy (modern) or localProxy (legacy), normalise result.

    A spider is 'modern' when it overrides proxy() (v2 entry) instead of
    localProxy() (legacy bridge). Whether it inherited the default is irrelevant.
    """
    proxy = getattr(spider, "proxy", None)
    # base.Spider.proxy carries a marker; a spider that overrides it is modern.
    modern = callable(proxy) and not getattr(proxy, "_compat_default_proxy", False)
    if modern:
        result = sync_result(spider.proxy(params))
        if not isinstance(result, (list, tuple)) or len(result) < 3:
            raise TypeError("Invalid proxy response")
        status, mime, body = result[:3]
        if isinstance(status, bool) or not isinstance(status, int) or not 100 <= status <= 599 \
                or not isinstance(mime, str):
            raise TypeError("Invalid proxy status or MIME")
        if isinstance(body, (bytearray, memoryview)):
            body = bytes(body)
        headers = result[3] if len(result) > 3 else None
        normalized = {}
        if isinstance(headers, dict):
            for key, value in headers.items():
                lower = str(key).lower()
                if lower in ("content-length", "transfer-encoding"):
                    continue
                normalized[str(key)] = ", ".join(str(v) for v in value) if isinstance(value, (list, tuple)) else str(value)
        return [status, mime, body, normalized]
    # legacy
    return sync_result(spider.localProxy(params))