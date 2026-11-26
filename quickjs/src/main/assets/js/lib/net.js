/* 新版 catvod 网络 API：Promise 请求、隔离 Session、二进制结果及限流批量调用。
 * 依赖宿主注入的少量全局桥接函数，旧全局 API（req/http）保持不变。 */
import {local, createCache, stringify} from './compat/storage.js';
export {local, stringify};

export function unsupported(name) { throw new Error('当前兼容层尚不支持 ' + name); }
const resources = new Set();
export function dispose() { for (const close of Array.from(resources)) close(); }

async function map(items, mapper, limit = 4) {
    if (!Array.isArray(items) || typeof mapper !== 'function' || !Number.isSafeInteger(limit) || limit < 1) throw new TypeError('Invalid map options');
    const results = new Array(items.length);
    let next = 0;
    async function worker() {
        while (next < items.length) { const index = next++; results[index] = await mapper(items[index], index); }
    }
    await Promise.all(Array.from({length: Math.min(items.length, limit)}, worker));
    return results;
}

// 每个网络客户端（root / 独立 session）各自维护一份按域名隔离的 cookie jar。
// 宿主桥接的 getCookie/setCookie 是空操作（root cookie 交由 App WebView 管理），
// 因此新版脚本依赖的 setCookie 后同域请求带上 cookie 必须在兼容层内闭环。
function cookieJar() {
    const jars = new Map();
    const hostOf = url => {
        try { return new URL(String(url)).hostname.toLowerCase(); } catch (_) { return ''; }
    };
    const fits = (domain, host) => domain === host || (host.endsWith('.' + domain) && !/^\d+\.\d+\.\d+\.\d+$/.test(host));
    const parse = text => {
        const out = [];
        for (const part of String(text == null ? '' : text).split(';')) {
            const index = part.indexOf('=');
            if (index < 1) continue;
            const name = part.slice(0, index).trim();
            if (!name || /^(domain|path|expires|max-age|secure|httponly|samesite)$/i.test(name)) continue;
            out.push([name, part.slice(index + 1).trim()]);
        }
        return out;
    };
    const jarFor = host => {
        if (!jars.has(host)) jars.set(host, new Map());
        return jars.get(host);
    };
    return {
        get(url) {
            const host = hostOf(url);
            if (!host) return '';
            const pairs = [];
            for (const [domain, jar] of jars) {
                if (!fits(domain, host)) continue;
                for (const [name, value] of jar) pairs.push(name + '=' + value);
            }
            return pairs.join('; ');
        },
        set(url, cookie) {
            const host = hostOf(url);
            if (!host) return;
            const jar = jarFor(host);
            if (cookie === null || cookie === undefined || cookie === '') { jar.clear(); return; }
            for (const [name, value] of parse(cookie)) jar.set(name, value);
        },
        clear() { jars.clear(); }
    };
}

function client(id = '') {
    let closed = false;
    const cache = createCache(!id);
    const cookies = cookieJar();
    const sleepers = new Set();
    const active = () => { if (closed) throw new Error('Network session is closed'); };
    const api = {
        async req(url, options = {}) {
            active();
            options = options == null ? {} : options;
            if (typeof options !== 'object' || Array.isArray(options)) throw new TypeError('Request options require an object');
            const settings = {...options};
            delete settings.async;
            delete settings.complete;
            const buffer = settings.buffer == null ? 0 : settings.buffer;
            if (!Number.isInteger(buffer) || buffer < 0 || buffer > 3) throw new TypeError('buffer must be 0..3');
            // 自动带上本客户端 jar 中匹配域名的 cookie；脚本显式传入的 Cookie 优先。
            const cookie = cookies.get(url);
            if (cookie) {
                const headers = {...(settings.headers || {})};
                const explicit = Object.keys(headers).find(key => key.toLowerCase() === 'cookie');
                if (!explicit) headers.Cookie = cookie;
                settings.headers = headers;
            }
            // 宿主直接回传结果对象（不再 stringify 成 JSON 字符串），省掉大数组在
            // 单线程 executor 上的 stringify + JSON.parse 往返；仅当收到字符串时兜底解析。
            const reply = await new Promise((resolve, reject) => {
                try { globalThis.__catvodRequest(String(url), stringify(settings), id, value => {
                    if (typeof value === 'string') { try { resolve(JSON.parse(value)); } catch (e) { reject(e); } }
                    else resolve(value);
                }); }
                catch (error) { reject(error); }
            });
            // 吸收响应里的 Set-Cookie，维持会话状态。
            if (!reply.error && reply.headers) {
                for (const [key, value] of Object.entries(reply.headers)) {
                    if (key.toLowerCase() !== 'set-cookie' || value == null) continue;
                    for (const item of Array.isArray(value) ? value : [value]) cookies.set(url, item);
                }
            }
            if (!reply.error && buffer === 3) reply.content = new Uint8Array(reply.content).buffer;
            return reply;
        },
        async json(url, options = {}) {
            if (options && options.buffer) throw new TypeError('JSON requests require text content');
            const result = await api.req(url, options);
            if (result.error) throw new Error(result.error);
            if (result.code < 200 || result.code >= 300) throw new Error('HTTP ' + result.code);
            return JSON.parse(result.content);
        },
        async sleep(ms) {
            active();
            if (!Number.isSafeInteger(ms) || ms < 0 || ms > 2147483647) throw new RangeError('Invalid sleep duration');
            await new Promise((resolve, reject) => {
                sleepers.add(reject);
                globalThis.setTimeout(() => { sleepers.delete(reject); resolve(); }, ms);
            });
            active();
        },
        map,
        batch(requests, limit = 4) { return map(requests, item => api.req(item.url, item.options), limit); },
        getCookie(url) {
            active();
            const own = cookies.get(url);
            if (own) return own;
            // 兼容层 jar 没有命中时，回退到宿主 WebView 的 cookie（root 客户端）。
            return typeof globalThis.__catvodGetCookie === 'function' ? globalThis.__catvodGetCookie(url, id) : '';
        },
        setCookie(url, cookie) { active(); cookies.set(url, cookie); },
        getUserAgent() { return typeof globalThis.getUserAgent === 'function' ? globalThis.getUserAgent() : ''; },
        ws() { return unsupported('net.ws'); },
        connect() { return unsupported('net.connect'); },
        stream() { return unsupported('net.stream'); },
        openStream() { return unsupported('net.openStream'); }
    };
    for (const name of Object.keys(cache)) if (name !== 'dispose') api[name] = (...args) => { active(); return cache[name](...args); };
    const close = () => {
        if (closed) return;
        closed = true;
        cache.dispose();
        cookies.clear();
        for (const reject of sleepers) reject(new Error('Network session is closed'));
        sleepers.clear();
        resources.delete(close);
        globalThis.__catvodClose(id);
    };
    resources.add(close);
    if (!id) api.session = () => { active(); return client(globalThis.__catvodSession()); };
    else api.close = close;
    api.download = () => unsupported('net.download');
    return api;
}

export const net = client();
export const js = {async eval() { return unsupported('js.eval 的独立受限执行环境'); }};
export const wasm = {compile() { return unsupported('wasm'); }};
export function proxyUrl(params = {}, local = true) {
    params = params == null ? {} : params;
    if (typeof params !== 'object' || Array.isArray(params) || typeof local !== 'boolean') throw new TypeError('Invalid proxy options');
    const values = {siteKey: String(globalThis.__catvodSiteKey || '')};
    for (const [key, value] of Object.entries(params)) {
        if (key === 'do' || key === 'siteKey') throw new TypeError('Reserved proxy parameter');
        if (typeof value !== 'string') throw new TypeError('Proxy values must be strings');
        Object.defineProperty(values, key, {value, enumerable: true});
    }
    return globalThis.getProxy(local) + '&' + Object.entries(values).map(([key, value]) => encodeURIComponent(key) + '=' + encodeURIComponent(value)).join('&');
}
export function link(name, target) {
    if (!target || typeof target !== 'object' || Array.isArray(target)) throw new TypeError('link requires a target object');
    return '[a=cr:' + stringify(target) + '/]' + String(name) + '[/a]';
}
export function page(items, pg, limit, total) {
    pg = Math.max(1, Number(pg));
    if (!Number.isSafeInteger(pg) || !Number.isSafeInteger(limit) || limit < 1) throw new RangeError('Invalid page options');
    if (total == null) { total = items.length; items = items.slice((pg - 1) * limit, pg * limit); }
    if (!Number.isSafeInteger(total) || total < 0) throw new RangeError('Invalid total');
    return {list: items, page: pg, pagecount: Math.max(1, Math.ceil(total / limit)), limit, total};
}
// 宿主函数逐项声明（当前 QuickJS 字节码加载器对解构导出绑定不稳定）。
export function s2t(...args) { return globalThis.s2t(...args); }
export function t2s(...args) { return globalThis.t2s(...args); }
export function openWeb(...args) { return globalThis.openWeb(...args); }
export function joinUrl(...args) { return globalThis.joinUrl(...args); }
export function md5X(...args) { return globalThis.md5X(...args); }
export function aesX(...args) { return globalThis.aesX(...args); }
export function rsaX(...args) { return globalThis.rsaX(...args); }
export const danmakuUrl = () => unsupported('danmakuUrl');
export const htmlQuery = (...args) => typeof globalThis.htmlQuery === 'function' ? globalThis.htmlQuery(...args) : unsupported('htmlQuery');
export const sha256X = (...args) => typeof globalThis.sha256X === 'function' ? globalThis.sha256X(...args) : unsupported('sha256X');
export const randomX = (...args) => typeof globalThis.randomX === 'function' ? globalThis.randomX(...args) : unsupported('randomX');
export const desX = (...args) => typeof globalThis.desX === 'function' ? globalThis.desX(...args) : unsupported('desX');