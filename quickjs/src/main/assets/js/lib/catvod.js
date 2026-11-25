/* 新版类式爬虫 SDK；仅向导入 catvod 的脚本提供新接口，旧全局 API 保持原样。 */
import {net, local, js, wasm, proxyUrl, link, page, unsupported} from './net.js';
export {net, local, js, wasm};
import {adapt} from './compat/entry.js';
export {proxyUrl, link, page, openWeb, s2t, t2s, joinUrl, htmlQuery, md5X, sha256X, randomX, aesX, desX, rsaX} from './net.js';
export async function dialog() { return unsupported('dialog 的交互回调桥接'); }
export const danmakuUrl = () => unsupported('danmakuUrl');

export class Spider {
    // 子类继承适配入口，旧站点启动器无需预先导入整个新 SDK。
    static __catvodAdapter(instance) { return adapt(instance); }
    constructor() {
        this.siteKey = String(globalThis.__catvodSiteKey || '');
        Object.assign(this, {net, local, js, wasm, dialog});
        // 绑定实例方法，支持将 this.method 直接传给 map，并兼容冻结的 prototype。
        const names = new Set(['constructor', ...Object.getOwnPropertyNames(this)]);
        for (let proto = Object.getPrototypeOf(this); proto && proto !== Object.prototype; proto = Object.getPrototypeOf(proto)) {
            for (const name of Object.getOwnPropertyNames(proto)) {
                if (names.has(name)) continue;
                names.add(name);
                const method = Object.getOwnPropertyDescriptor(proto, name).value;
                if (typeof method === 'function') Object.defineProperty(this, name, {value: method.bind(this), writable: true, configurable: true});
            }
        }
    }
    init(extend = '') {}
    homeContent(filter) { return {class: []}; }
    homeVideoContent() { return {list: []}; }
    categoryContent(tid, pg, filter, extend) { return {list: []}; }
    detailContent(ids) { return {list: []}; }
    searchContent(key, quick, pg = '1') { return {list: []}; }
    playerContent(flag, id, vipFlags) { return {}; }
    liveContent(url) { return ''; }
    manualVideoCheck() { return false; }
    isVideoFormat(url) { return false; }
    proxy(params) { return [404, 'text/plain', '']; }
    action(action) { return {}; }
    destroy() {}
    getLogo() { return ''; }
    proxyUrl(params, local = true) { return proxyUrl(params, local); }
    danmakuUrl(id) { return danmakuUrl(id); }
    link(name, target) { return link(name, target); }
    page(items, pg, limit, total) { return page(items, pg, limit, total); }
    log(message) { console.log(message); }
}