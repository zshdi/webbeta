/* 将新版 Spider 类接口映射到现有 Java 派送器，集中处理序列化与代理正文。 */
import {stringify, dispose} from '../net.js';

function output(value, name) {
    if (name === 'liveContent' && typeof value === 'string') return value;
    if (!value || typeof value !== 'object') throw new TypeError(name + ' must return an object or array');
    return stringify(value);
}

const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
function base64Of(bytes) {
    const view = new Uint8Array(bytes);
    let out = '';
    for (let i = 0; i < view.length; i += 3) {
        const b0 = view[i], b1 = i + 1 < view.length ? view[i + 1] : -1, b2 = i + 2 < view.length ? view[i + 2] : -1;
        out += B64[b0 >> 2];
        out += B64[((b0 & 3) << 4) | (b1 < 0 ? 0 : b1 >> 4)];
        out += b1 < 0 ? '=' : B64[((b1 & 15) << 2) | (b2 < 0 ? 0 : b2 >> 6)];
        out += b2 < 0 ? '=' : B64[b2 & 63];
    }
    return out;
}

function proxy(result) {
    if (!Array.isArray(result) || result.length < 3) throw new TypeError('Invalid proxy response');
    const [status, mime, original, headers] = result;
    if (!Number.isInteger(status) || status < 100 || status > 599 || typeof mime !== 'string') throw new TypeError('Invalid proxy status or MIME');
    let body = original;
    let flag = result[4];
    // 本地旧派送器把 proxy 结果 JSON 序列化后交给 Java，Java 的 getStream() 只认
    // byte[] 或「Base64 字符串 + 第 5 格标记 1」。TypedArray/ArrayBuffer 统一转成
    // Base64 字符串并置标记，避免被 stringify 成 "[91,112,...]" 当普通文本。
    if (body instanceof ArrayBuffer) { body = base64Of(body); flag = 1; }
    else if (ArrayBuffer.isView(body)) { body = base64Of(body.buffer.slice(body.byteOffset, body.byteOffset + body.byteLength)); flag = 1; }
    const normalized = {};
    for (const [key, value] of Object.entries(headers || {})) {
        if (/^(content-length|transfer-encoding)$/i.test(key)) continue;
        normalized[key] = Array.isArray(value) ? value.join(', ') : String(value);
    }
    return [status, mime, body, normalized, flag];
}

export function adapt(api) {
    const wrapper = {};
    const names = {home: 'homeContent', homeVod: 'homeVideoContent', category: 'categoryContent', detail: 'detailContent',
        search: 'searchContent', play: 'playerContent', live: 'liveContent', action: 'action',
        recommendContent: 'recommendContent', commentContent: 'commentContent'};
    for (const [old, name] of Object.entries(names)) wrapper[old] = async (...args) => output(await api[name](...args), name);
    // The host dispatcher passes a single id to detail(), but v2 detailContent(ids)
    // expects the full id array (hongguo.js feeds ids straight into net.map).
    wrapper.detail = async ids => output(await api.detailContent(Array.isArray(ids) ? ids : [ids]), 'detailContent');
    wrapper.search = async (key, quick, pg = '1') => output(await api.searchContent(key, quick, pg), 'searchContent');
    wrapper.init = extend => api.init(extend);
    wrapper.destroy = () => { dispose(); return api.destroy(); };
    wrapper.logo = () => api.getLogo();
    wrapper.sniffer = () => api.manualVideoCheck();
    wrapper.isVideo = url => api.isVideoFormat(url);
    wrapper.proxy = async params => proxy(await api.proxy(params));
    return wrapper;
}