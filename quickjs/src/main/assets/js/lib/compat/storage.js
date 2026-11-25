/* 新版 Local 与 TTL 缓存；独立命名空间避免改动旧脚本 local 的存储语义。 */
const native = globalThis.local;
const scope = 'catvod_v1_' + String(globalThis.__catvodSiteKey || '');
export const local = {
    get(key, fallback = null) {
        const text = native.get(scope, String(key));
        return text ? JSON.parse(text) : fallback;
    },
    set(key, value) { native.set(scope, String(key), stringify(value)); },
    delete(key) { native.delete(scope, String(key)); }
};

export function stringify(value) {
    const json = JSON.stringify(value, (key, item) => {
        if (item && typeof item.then === 'function') throw new TypeError('Unresolved Promise in JSON');
        return item;
    });
    if (json === undefined) throw new TypeError('Value must be JSON');
    return json;
}

export function createCache(persistent = true) {
    const entries = new Map(), pending = new Map();
    let generation = 0;
    const persistScope = scope + '_ttl';
    function read(key, persist) {
        if (!entries.has(key) && persist) {
            const value = native.get(persistScope, key);
            if (value) entries.set(key, JSON.parse(value));
        }
        return entries.get(key);
    }
    function load(key, options, loader) {
        if (pending.has(key)) return pending.get(key);
        const epoch = generation;
        const job = Promise.resolve().then(loader).then(value => {
            const copy = JSON.parse(stringify(value));
            if (epoch === generation && options.ttl > 0) {
                const entry = {value: copy, expires: Date.now() + options.ttl};
                entries.set(key, entry);
                if (options.persist) {
                    native.set(persistScope, key, stringify(entry));
                    const keys = JSON.parse(native.get(persistScope, '__keys') || '[]');
                    if (!keys.includes(key)) native.set(persistScope, '__keys', stringify(keys.concat(key)));
                }
            }
            return copy;
        }).finally(() => { if (pending.get(key) === job) pending.delete(key); });
        pending.set(key, job);
        return job;
    }
    function validate(key, options, loader) {
        if (typeof key !== 'string' || !key || key === '__keys') throw new TypeError('Invalid cache key');
        if (!options || !Number.isSafeInteger(options.ttl) || options.ttl < 0) throw new TypeError('Invalid cache TTL');
        if (options.persist && !persistent) throw new TypeError('Session cache cannot persist');
        if (typeof loader !== 'function') throw new TypeError('Cache loader must be a function');
    }
    return {
        dispose() { generation++; pending.clear(); entries.clear(); },
        async cached(key, options, loader) {
            validate(key, options, loader);
            const entry = read(key, options.persist);
            if (options.ttl > 0 && entry) {
                if (entry.expires > Date.now()) return JSON.parse(stringify(entry.value));
                if (options.stale !== false) {
                    load(key, options, loader).catch(error => console.error(String(error)));
                    return JSON.parse(stringify(entry.value));
                }
            }
            return load(key, options, loader);
        },
        async cachedText(key, options, loader) { return stringify(await this.cached(key, options, loader)); },
        peek(key) { const entry = read(key, persistent); return entry ? JSON.parse(stringify(entry.value)) : null; },
        refresh(key, options, loader) {
            validate(key, options, loader);
            load(key, options, loader).catch(error => console.error(String(error)));
        },
        clearCache(key) {
            generation++;
            pending.clear();
            if (key == null) entries.clear(); else entries.delete(key);
            if (persistent) {
                const keys = JSON.parse(native.get(persistScope, '__keys') || '[]');
                for (const item of keys) if (key == null || item === key) native.delete(persistScope, item);
                native.set(persistScope, '__keys', stringify(key == null ? [] : keys.filter(item => item !== key)));
            }
        }
    };
}
