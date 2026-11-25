import re
import os
import json
import time
from urllib.parse import quote
import requests
from lxml import etree
from com.github.catvod import Proxy
from com.chaquo.python import Python
from abc import abstractmethod, ABCMeta
from importlib.machinery import SourceFileLoader
from threading import Lock

_SPIDER_LOCK = Lock()


class Spider(metaclass=ABCMeta):
    _instance = None
    def __init__(self):
            self.extend = ''
    def __new__(cls, *args, **kwargs):
        # 单例在并发加载（多个站点的 spider 由不同线程池初始化）时曾被同时创建：
        # 双重检查加模块级锁保证同一子类只有一个实例，避免后写覆盖先写的状态。
        # 每个子类持有自己的 _instance，锁共享即可（粒度足够且无死锁）。
        if cls._instance is None:
            with _SPIDER_LOCK:
                if cls._instance is None:
                    cls._instance = super().__new__(cls)
        return cls._instance

    @abstractmethod
    def init(self, extend=""):
        pass

    def homeContent(self, filter):
        pass

    def homeVideoContent(self):
        pass

    def categoryContent(self, tid, pg, filter, extend):
        pass

    def detailContent(self, ids):
        pass

    def searchContent(self, key, quick, pg="1"):
        pass

    def playerContent(self, flag, id, vipFlags):
        pass

    def liveContent(self, url):
        pass

    def localProxy(self, param):
        pass

    # --- FongMi/TV v2 modern API defaults -----------------------------------
    # Marked so compat/runtime.py can tell a spider that overrides proxy() (new
    # style) from one still using localProxy() (legacy bridge).
    def proxy(self, params):
        return [404, "text/plain", ""]
    proxy._compat_default_proxy = True

    def proxyUrl(self, params=None, local=True):
        if params is None:
            params = {}
        if not isinstance(params, dict) or any(not isinstance(k, str) or not isinstance(v, str) for k, v in params.items()):
            raise TypeError("Proxy parameters require a dict with string keys and values")
        query = {"do": "py"}
        query.update(params)
        return f'{Proxy.getUrl(local)}?' + '&'.join(
            f'{k}={quote(str(v), safe="")}' for k, v in query.items())

    def danmakuUrl(self, id):
        return ""

    def getLogo(self):
        return ""

    @staticmethod
    def link(name, target):
        if not isinstance(target, dict):
            raise TypeError("link requires a target dict")
        return '[a=cr:' + json.dumps(target, ensure_ascii=False, separators=(",", ":")) + '/]' + str(name) + '[/a]'

    @staticmethod
    def page(items, pg, limit, total=None):
        pg = max(1, int(pg))
        if limit < 1:
            raise ValueError("page requires a positive limit")
        if total is None:
            total = len(items)
            items = items[(pg - 1) * limit: pg * limit]
        return {"list": items, "page": pg, "pagecount": max(1, (total + limit - 1) // limit),
                "limit": limit, "total": total}

    def isVideoFormat(self, url):
        pass

    def manualVideoCheck(self):
        pass

    def action(self, action):
        pass

    def destroy(self):
        pass

    def getName(self):
        pass

    def getDependence(self):
        return []

    def loadSpider(self, name):
        return self.loadModule(name).Spider()

    def loadModule(self, name):
        # Resolve dependencies from the app cache dir, matching where Java's
        # Spider.download() (Path.py(name)) stores them. `Python` is imported at
        # module top level so Chaquopy's static import scan keeps it on-device;
        # a function-local Java import is not scanned and raises
        # "ModuleNotFoundError: No module named 'com'" at runtime.
        cache_dir = str(Python.getPlatform().getApplication().getCacheDir().getAbsolutePath())
        path = os.path.join(os.path.join(cache_dir, 'py'), f'{name}.py')
        return SourceFileLoader(name, path).load_module()

    def regStr(self, reg, src, group=1):
        m = re.search(reg, src)
        src = ''
        if m:
            src = m.group(group)
        return src

    def removeHtmlTags(self, src):
        clean = re.compile('<.*?>')
        return re.sub(clean, '', src)

    def cleanText(self, src):
        clean = re.sub('[\U0001F600-\U0001F64F\U0001F300-\U0001F5FF\U0001F680-\U0001F6FF\U0001F1E0-\U0001F1FF]', '', src)
        return clean

    def fetch(self, url, params=None, cookies=None, headers=None, timeout=5, verify=True, stream=False, allow_redirects = True):
        rsp = requests.get(url, params=params, cookies=cookies, headers=headers, timeout=timeout, verify=verify, stream=stream, allow_redirects=allow_redirects)
        rsp.encoding = 'utf-8'
        return rsp

    def post(self, url, params=None, data=None, json=None, cookies=None, headers=None, timeout=5, verify=True, stream=False, allow_redirects = True):
        rsp = requests.post(url, params=params, data=data, json=json, cookies=cookies, headers=headers, timeout=timeout, verify=verify, stream=stream, allow_redirects=allow_redirects)
        rsp.encoding = 'utf-8'
        return rsp

    def html(self, content):
        return etree.HTML(content)

    def str2json(str):
        return json.loads(str)

    def json2str(str):
        return json.dumps(str, ensure_ascii=False)
    
    def getProxyUrl(self, local=True):
        return f'{Proxy.getUrl(local)}?do=py'

    def log(self, msg):
        if isinstance(msg, dict) or isinstance(msg, list):
            print(json.dumps(msg, ensure_ascii=False))
        else:
            print(f'{msg}')

    def getCache(self, key):
        value = self.fetch(f'http://127.0.0.1:{Proxy.getPort()}/cache?do=get&key={key}', timeout=5).text
        if len(value) > 0:
            if value.startswith('{') and value.endswith('}') or value.startswith('[') and value.endswith(']'):
                value = json.loads(value)
                if type(value) == dict:
                    if not 'expiresAt' in value or value['expiresAt'] >= int(time.time()):
                        return value
                    else:
                        self.delCache(key)
                        return None
            return value
        else:
            return None

    def setCache(self, key, value):
        if type(value) in [int, float]:
            value = str(value)
        if len(value) > 0:
            if type(value) == dict or type(value) == list:
                value = json.dumps(value, ensure_ascii=False)
        r = self.post(f'http://127.0.0.1:{Proxy.getPort()}/cache?do=set&key={key}', data={"value": value}, timeout=5)
        return 'succeed' if r.status_code == 200 else 'failed'

    def delCache(self, key):
        r = self.fetch(f'http://127.0.0.1:{Proxy.getPort()}/cache?do=del&key={key}', timeout=5)
        return 'succeed' if r.status_code == 200 else 'failed'
