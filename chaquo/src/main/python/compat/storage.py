"""Modern Local / TTL cache for the Python compatibility layer.

Local is site-isolated and backed by the app's SharedPreferences (Prefers),
the same store the legacy /cache bridge uses but under a separate namespace,
so old scripts' cache values are never read by new scripts and vice versa.
TTL cache is in-memory per spider instance; ``persist`` mirrors entries into
Local. Background refreshes are bounded by a single daemon worker.
"""
import json
import time
from concurrent.futures import ThreadPoolExecutor
from threading import RLock


def encode(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))


def _prefers():
    try:
        from com.github.catvod.utils import Prefers
        return Prefers
    except Exception:
        return None


class Local:
    def __init__(self, site_key, suffix=""):
        self._store = _prefers()
        self._prefix = "cache_catvod_v1_" + str(site_key or "") + suffix + "_"
        self._memory = {}

    def get(self, key, fallback=None):
        name = self._prefix + str(key)
        text = None
        if self._store is not None:
            try:
                text = self._store.getString(name)
            except Exception:
                text = None
        if not text:
            text = self._memory.get(name)
        if text:
            try:
                return json.loads(str(text))
            except Exception:
                return fallback
        return fallback

    def set(self, key, value):
        name = self._prefix + str(key)
        data = encode(value)
        self._memory[name] = data
        if self._store is not None:
            try:
                self._store.put(name, data)
            except Exception:
                pass

    def delete(self, key):
        name = self._prefix + str(key)
        self._memory.pop(name, None)
        if self._store is not None:
            try:
                self._store.remove(name)
            except Exception:
                pass


class Cache:
    """TTL/stale/persist cache. Same contract as the JS compatibility layer."""
    def __init__(self, local=None):
        self._local = local
        self._items = {}
        self._pending = {}
        self._lock = RLock()
        self._generation = 0
        self._closed = False
        self._workers = ThreadPoolExecutor(max_workers=1, thread_name_prefix="crawler-cache")

    def _validate(self, key, options, loader):
        if self._closed:
            raise RuntimeError("Cache is closed")
        if not isinstance(key, str) or not key or key == "__keys":
            raise ValueError("Invalid cache key")
        if not isinstance(options, dict) or isinstance(options.get("ttl"), bool) \
                or not isinstance(options.get("ttl"), int) or options["ttl"] < 0:
            raise ValueError("Invalid cache TTL")
        if options.get("persist") and self._local is None:
            raise ValueError("Session cache cannot persist")
        if not callable(loader):
            raise TypeError("Cache loader must be callable")

    def _read(self, key, persist=False):
        with self._lock:
            if key not in self._items and persist and self._local is not None:
                entry = self._local.get(key)
                if isinstance(entry, dict):
                    self._items[key] = entry
            return self._items.get(key)

    def _load(self, key, options, loader):
        with self._lock:
            pending = self._pending.get(key)
            if pending is not None:
                return pending()
            generation = self._generation
            future = self._workers.submit(loader)

            def finish():
                try:
                    value = json.loads(encode(future.result()))
                    if not self._closed and generation == self._generation and options.get("ttl", 0) > 0:
                        entry = {"value": value, "expires": time.time() * 1000 + options["ttl"]}
                        self._items[key] = entry
                        if options.get("persist") and self._local is not None:
                            self._local.set(key, entry)
                            keys = self._local.get("__keys", [])
                            if key not in keys:
                                self._local.set("__keys", keys + [key])
                    return value
                finally:
                    with self._lock:
                        if self._pending.get(key) is finish:
                            self._pending.pop(key, None)

            self._pending[key] = finish
            return finish()

    def cached(self, key, options, loader):
        self._validate(key, options, loader)
        entry = self._read(key, bool(options.get("persist")))
        if options["ttl"] > 0 and isinstance(entry, dict):
            if entry.get("expires", 0) > time.time() * 1000:
                return json.loads(encode(entry.get("value")))
            if options.get("stale", True):
                try:
                    self._load(key, options, loader)
                except Exception:
                    pass
                return json.loads(encode(entry.get("value")))
        return self._load(key, options, loader)

    def cachedText(self, key, options, loader):
        return encode(self.cached(key, options, loader))

    def peek(self, key):
        entry = self._read(key, True)
        return json.loads(encode(entry.get("value"))) if isinstance(entry, dict) else None

    def refresh(self, key, options, loader):
        self._validate(key, options, loader)
        try:
            self._load(key, options, loader)
        except Exception:
            pass

    def clearCache(self, key=None):
        with self._lock:
            self._generation += 1
            self._pending.clear()
            if key is None:
                self._items.clear()
            else:
                self._items.pop(key, None)
        if self._local is not None:
            keys = self._local.get("__keys", [])
            for item in keys:
                if key is None or item == key:
                    self._local.delete(item)
            self._local.set("__keys", [] if key is None else [k for k in keys if k != key])

    def close(self):
        if self._closed:
            return
        self._closed = True
        self.clearCache()
        self._workers.shutdown(wait=False, cancel_futures=True)
