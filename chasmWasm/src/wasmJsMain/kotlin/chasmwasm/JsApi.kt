@file:OptIn(ExperimentalWasmJsInterop::class)

package chasmwasm

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

// ---------------------------------------------------------------------------
// JS interop surface. All these functions are provided by bootstrap.js in
// chasmWasm/dist/bootstrap.js.
// ---------------------------------------------------------------------------

/** A Kotlin lambda handed to JS once at boot; the browser re-enters chasm through it. */
external fun chasmBridgeRegisterDispatch(dispatch: (id: Int, args: JsAny?) -> JsAny?)

external fun chasmLog(message: String)
external fun chasmLogError(message: String)

/** Base64 of the guest compose wasm binary, prefetched by the bootstrap. */
external fun chasmGetGuestWasmBase64(): String

/** Real glue function for a wasm import, looked up by (module, name). */
external fun chasmGetGlueFunction(moduleName: String, entityName: String): JsAny?

/** The `'` imported string constant: the import name itself as a JS string. */
external fun chasmStringConstant(name: String): JsAny?

/** JS values for guest globals imported from the `intrinsics` module (e.g. the WebAssembly.Memory object). */
external fun chasmIntrinsicGlobal(name: String): JsAny?

// --- JS argument array building -------------------------------------------------
external fun chasmMkArgs(): JsAny
external fun chasmPushI32(args: JsAny, value: Int)
external fun chasmPushI64(args: JsAny, value: String)
external fun chasmPushF64(args: JsAny, value: Double)
external fun chasmPushAny(args: JsAny, value: JsAny?)
external fun chasmPushNull(args: JsAny)
external fun chasmPushUndefined(args: JsAny)
external fun chasmPushString(args: JsAny, value: String)
external fun chasmPushBool(args: JsAny, value: Boolean)

// --- JS call + result inspection -------------------------------------------------
external fun chasmCall(fn: JsAny?, args: JsAny): JsAny?
external fun chasmCallOk(result: JsAny?): Boolean
external fun chasmCallValue(result: JsAny?): JsAny?
external fun chasmCallThrown(result: JsAny?): JsAny?

external fun chasmArrayLength(args: JsAny?): Int
external fun chasmArrayAt(args: JsAny?, index: Int): JsAny?
external fun chasmAsInt(value: JsAny?): Int
external fun chasmAsDouble(value: JsAny?): Double
external fun chasmAsLong(value: JsAny?): String
external fun chasmAsString(value: JsAny?): String
external fun chasmIsNullOrUndefined(value: JsAny?): Boolean
external fun chasmIsUndefined(value: JsAny?): Boolean

/** JS number wrappers for i31 / boxed reference payloads crossing into JS. */
external fun chasmIntToJs(value: Int): JsAny
external fun chasmDoubleToJs(value: Double): JsAny

// --- guest GC reference identity proxies ----------------------------------------
external fun chasmMakeProxy(id: Int): JsAny?
external fun chasmProxyId(value: JsAny?): Int

// --- guest funcref -> JS callable wrappers ---------------------------------------
external fun chasmMakeClosure(id: Int): JsAny?
external fun chasmClosureId(value: JsAny?): Int

// --- dispatch result handoff ----------------------------------------------------
external fun chasmSetDispatchResult(value: JsAny?)
external fun chasmTakeDispatchResult(): JsAny?

// --- ArrayBuffer -> base64 (for memory bridging) --------------------------------
external fun chasmArrayBufferBase64(buffer: JsAny?): String

/** Builds a JS string from an array of UTF-16 char codes (for js-string builtins). */
external fun chasmStringFromCharCodes(codes: JsAny): JsAny
