/*
 * QuickJS 爬虫入口：兼容旧全局 API 与新版 catvod Spider 类。
 * 三分流：__jsEvalReturn(老) / default.__catvodAdapter(新 class) / default(过渡)。
 */
import * as spider from '%s'

if (!globalThis.__JS_SPIDER__) {
    if (spider.__jsEvalReturn) {
        globalThis.req = http
        globalThis.__JS_SPIDER__ = spider.__jsEvalReturn()
    } else if (typeof spider.default === 'function' && typeof spider.default.__catvodAdapter === 'function') {
        globalThis.__catvodClassSpider = true
        globalThis.__JS_SPIDER__ = spider.default.__catvodAdapter(new spider.default())
    } else if (spider.default) {
        globalThis.__JS_SPIDER__ = typeof spider.default === 'function' ? spider.default() : spider.default
    }
}