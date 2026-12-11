// Chasm bridge bootstrap.
//
// Runs in the browser BEFORE the chasm driver starts. It loads the *real*
// JS glue of the compose guest (import-object.mjs, js-builtins.mjs, skiko.mjs),
// exposes generic plumbing to the driver, then imports the driver mjs which
// runs Kotlin main() (the chasm interpreter hosting the compose wasm).
(async function () {
    const tag = (...a) => console.log('%c[chasm]', 'color:#7c3aed', ...a);

    let guestWasmBase64 = null;
    let jsCode = null;
    let jsString = null;
    let skikoModule = null;

    async function preload() {
        const guestImportObject = await import('./guest/KMPWasmTest-webApp.import-object.mjs');
        const importObject = guestImportObject.importObject;
        jsCode = importObject.js_code;
        jsString = importObject['wasm:js-string'];

        // skiko runs natively in the browser; the driver forwards the guest's
        // './skiko.mjs' imports to these real exports.
        skikoModule = await import('./guest/skiko.mjs');

        const response = await fetch('./guest/KMPWasmTest-webApp.wasm');
        const bytes = new Uint8Array(await response.arrayBuffer());
        let binary = '';
        const chunk = 0x8000;
        for (let i = 0; i < bytes.length; i += chunk) {
            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
        }
        guestWasmBase64 = btoa(binary);
    }

    try {
        await preload();
    } catch (e) {
        console.error('[chasm] preload failed', e);
        throw e;
    }

    globalThis.chasmGetGuestWasmBase64 = () => guestWasmBase64;
    globalThis.chasmLog = (m) => tag(m);
    globalThis.chasmLogError = (m) => console.error('[chasm]', m);

    // --- guest glue lookup, indexed by the wasm import (module, name) ---
    globalThis.chasmGetGlueFunction = (moduleName, entityName) => {
        switch (moduleName) {
            case 'js_code': return jsCode[entityName];
            case 'wasm:js-string': return jsString[entityName];
            case './skiko.mjs': return skikoModule[entityName];
            default: return undefined;
        }
    };

    // --- driver re-entry: the driver registers a callable, the browser calls it later ---
    globalThis.chasmBridgeRegisterDispatch = (dispatch) => {
        globalThis.__chasmDispatch = dispatch;
    };

    // --- generic JS argument plumbing ---
    globalThis.chasmMkArgs = () => [];
    globalThis.chasmPushI32 = (a, v) => a.push(v);
    globalThis.chasmPushI64 = (a, s) => a.push(BigInt(s));
    globalThis.chasmPushF64 = (a, v) => a.push(v);
    globalThis.chasmPushAny = (a, v) => a.push(v === undefined ? undefined : v);
    globalThis.chasmPushNull = (a) => a.push(null);
    globalThis.chasmPushUndefined = (a) => a.push(undefined);
    globalThis.chasmPushString = (a, s) => a.push(s);
    globalThis.chasmPushBool = (a, v) => a.push(!!v);

    globalThis.chasmCall = (fn, args) => {
        try {
            const v = fn.apply(undefined, args);
            return { ok: true, v: v === undefined ? null : v };
        } catch (e) {
            return { ok: false, v: e };
        }
    };
    globalThis.chasmCallOk = (r) => r && r.ok === true;
    globalThis.chasmCallValue = (r) => (r ? r.v : null);
    globalThis.chasmCallThrown = (r) => (r ? r.v : null);

    globalThis.chasmArrayLength = (a) => a.length;
    globalThis.chasmArrayAt = (a, i) => a[i];
    globalThis.chasmAsInt = (v) => (v | 0);
    globalThis.chasmAsDouble = (v) => Number(v);
    globalThis.chasmAsLong = (v) => BigInt.asIntN(64, v).toString();
    globalThis.chasmAsString = (v) => String(v);
    globalThis.chasmIsNullOrUndefined = (v) => v == null;
    globalThis.chasmIsUndefined = (v) => v === undefined;
    globalThis.chasmIntToJs = (v) => v;
    globalThis.chasmDoubleToJs = (v) => v;

    // --- identity proxies for guest GC references crossing into JS ---
    globalThis.chasmMakeProxy = (id) => ({ __chasmProxy: id });
    globalThis.chasmProxyId = (v) => (v && typeof v === 'object' && '__chasmProxy' in v ? v.__chasmProxy : 0);

    // --- JS-callable wrappers for guest funcrefs ---
    globalThis.chasmMakeClosure = (id) => {
        const fn = (...args) => {
            globalThis.__chasmDispatchCount = (globalThis.__chasmDispatchCount || 0) + 1;
            globalThis.__chasmDispatchLastId = id;
            globalThis.__chasmDispatchLastAt = Date.now();
            document.documentElement.setAttribute(
                'data-chasm-dispatches', String(globalThis.__chasmDispatchCount),
            );
            document.documentElement.setAttribute('data-chasm-last-id', String(id));
            return globalThis.__chasmDispatch(id, args);
        };
        fn.__chasmClosure = id;
        return fn;
    };
    globalThis.chasmClosureId = (v) => (v && typeof v === 'function' && '__chasmClosure' in v ? v.__chasmClosure : 0);

    // --- dispatch result handoff (avoids marshaling outside of host context) ---
    let dispatchResult = null;
    globalThis.chasmSetDispatchResult = (v) => { dispatchResult = v; };
    globalThis.chasmTakeDispatchResult = () => dispatchResult;

    // --- imported string constants (module "'") ---
    globalThis.chasmStringConstant = (name) => name;

    // --- guest globals imported from `intrinsics` ---
    let intrinsicMemory = null;
    globalThis.chasmIntrinsicGlobal = (name) => {
        if (name === 'memory') {
            if (intrinsicMemory === null) {
                intrinsicMemory = new WebAssembly.Memory({ initial: 0 });
            }
            return intrinsicMemory;
        }
        return null;
    };

    // --- ArrayBuffer -> base64 (for copyArrayBufferToWasmMemory bridging) ---
    globalThis.chasmArrayBufferBase64 = (ab) => {
        const bytes = new Uint8Array(ab);
        let binary = '';
        const chunk = 0x8000;
        for (let i = 0; i < bytes.length; i += chunk) {
            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
        }
        return btoa(binary);
    };

    // --- JS string from UTF-16 char codes (for wasm:js-string builtins) -------------
    globalThis.chasmStringFromCharCodes = (codes) => String.fromCharCode.apply(undefined, codes);

    tag('guest glue loaded; starting chasm driver');
    try {
        await import('./KMPWasmTest-chasmWasm.mjs');
    } catch (e) {
        console.error('[chasm] driver failed to start', e);
    }
})();
