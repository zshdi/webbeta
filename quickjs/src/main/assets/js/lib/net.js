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

function client(id = '') {
    let closed = false;
    const cache = createCache(!id);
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
            const reply = await new Promise((resolve, reject) => {
                try { globalThis.__catvodRequest(String(url), stringify(settings), id, text => { try { resolve(JSON.parse(text)); } catch (e) { reject(e); } }); }
                catch (error) { reject(error); }
            });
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
        getCookie(url) { active(); return globalThis.__catvodGetCookie(url, id); },
        setCookie(url, cookie) { active(); globalThis.__catvodSetCookie(url, cookie, id); },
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