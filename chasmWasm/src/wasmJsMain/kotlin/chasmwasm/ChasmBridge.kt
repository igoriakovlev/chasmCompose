@file:OptIn(InternalChasmApi::class, ExperimentalWasmJsInterop::class, UnsafeWasmMemoryApi::class)

package chasmwasm

import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.extern.createExternRef
import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.global
import io.github.charlietap.chasm.embedding.instance
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.memory
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.ExternRef
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.tag
import io.github.charlietap.chasm.embedding.validate
import io.github.charlietap.chasm.executor.invoker.FunctionInvoker
import io.github.charlietap.chasm.memory.globalMemoryAllocator
import io.github.charlietap.chasm.host.HostExternKind
import io.github.charlietap.chasm.host.HostExternReference
import io.github.charlietap.chasm.host.HostFunction
import io.github.charlietap.chasm.host.HostFunctionException
import io.github.charlietap.chasm.host.HostModuleInstance
import io.github.charlietap.chasm.host.HostParameters
import io.github.charlietap.chasm.host.HostReference
import io.github.charlietap.chasm.host.HostReferenceRoot
import io.github.charlietap.chasm.host.HostResources
import io.github.charlietap.chasm.host.HostResults
import io.github.charlietap.chasm.host.HostStack
import io.github.charlietap.chasm.host.HostTag
import io.github.charlietap.chasm.host.ModuleIndex
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.readI64
import io.github.charlietap.chasm.host.readF32
import io.github.charlietap.chasm.host.readF64
import io.github.charlietap.chasm.host.readRawReference
import io.github.charlietap.chasm.host.withExceptions
import io.github.charlietap.chasm.host.withExterns
import io.github.charlietap.chasm.host.withGc
import io.github.charlietap.chasm.host.withMemory
import io.github.charlietap.chasm.host.withReferences
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.host.writeI64
import io.github.charlietap.chasm.host.writeF32
import io.github.charlietap.chasm.host.writeF64
import io.github.charlietap.chasm.host.writeRawReference
import io.github.charlietap.chasm.runtime.address.Address
import io.github.charlietap.chasm.runtime.encoder.ReferenceValueDecoder
import io.github.charlietap.chasm.runtime.encoder.ReferenceValueEncoder
import io.github.charlietap.chasm.runtime.ext.function
import io.github.charlietap.chasm.runtime.ext.toFunctionAddress
import io.github.charlietap.chasm.runtime.ext.toLongFromBoxed
import io.github.charlietap.chasm.runtime.resource.allocation.HostFunctionAllocator
import io.github.charlietap.chasm.runtime.type.ExternalType
import io.github.charlietap.chasm.runtime.value.ExecutionValue
import io.github.charlietap.chasm.runtime.value.NumberValue
import io.github.charlietap.chasm.runtime.value.ReferenceValue
import io.github.charlietap.chasm.type.AbstractHeapType
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.HeapType
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.ReferenceType
import io.github.charlietap.chasm.type.ResultType
import io.github.charlietap.chasm.type.ValueType
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.fold
import kotlin.io.encoding.Base64
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator

// ---------------------------------------------------------------------------
// Raw chasm reference encoding tags (see io.github.charlietap.chasm.host.HostReference).
// ---------------------------------------------------------------------------
private const val RV_SHIFT_BITS = 8
private const val RV_TYPE_MASK = 0xffL
private const val RV_NULL = 1L
private const val RV_I31 = 2L
private const val RV_STRUCT = 3L
private const val RV_ARRAY = 4L
private const val RV_FUNCTION = 5L
private const val RV_HOST = 6L
private const val RV_EXCEPTION = 7L
private const val RV_EXTERN = 8L

/**
 * Bridges a compose wasmJs application, interpreted by chasm, to the real
 * browser environment:
 *
 *  - the compose wasm binary is decoded, validated and instantiated in chasm;
 *  - every wasm import is bridged generically:
 *      - `js_code` and `./skiko.mjs` functions are forwarded to the real JS
 *        glue (loaded natively by bootstrap.js), with automatic value
 *        translation in both directions;
 *      - `wasm:js-string` builtins are forwarded (string-typed ones) or
 *        implemented against the chasm GC heap (array-typed ones);
 *      - the "'" imported string constants become externref globals;
 *      - `intrinsics` memory/tag are provided natively by chasm;
 *  - guest funcrefs (closures handed to JS) become JS callables that re-enter
 *    the interpreter through chasm's [FunctionInvoker];
 *  - the exported `_start` is invoked to boot the compose app.
 */
class ChasmBridge {

    private lateinit var store: Store
    private lateinit var guestModule: Module
    private lateinit var guestInstance: Instance

    private val runtimeConfig = RuntimeConfig(debugInfo = true)

    @OptIn(InternalChasmApi::class)
    private val runtimeStore get() = store.store

    @OptIn(InternalChasmApi::class)
    private val guestRuntimeInstance get() = guestInstance.instance

    // Index of the guest's `intrinsics` imports (memory + exception tag).
    private var memoryImportIndex = -1
    private var tagImportIndex = -1

    // Registry of guest GC references represented in JS by identity proxies.
    private val proxyRaw = HashMap<Int, HostReference>()
    private val proxyIdByRaw = HashMap<Long, Int>()
    private val proxyJs = HashMap<Int, JsAny?>()

    // Registry of guest funcrefs represented in JS by callable wrappers.
    private val closureRaw = HashMap<Int, HostReference>()
    private val closureAddress = HashMap<Int, Address.Function>()
    private val closureType = HashMap<Int, FunctionType>()
    private val closureJs = HashMap<Int, JsAny?>()

    private var nextId = 1

    // A host function that marshals a closure invocation (JS values -> chasm
    // values, nested interpreter call, results -> JS values). Allocated once
    // and invoked through [FunctionInvoker] by the driver's dispatch lambda.
    private var bridgeInvokerAddress: Address.Function? = null

    // Extern refs created for the "'" string-constant globals; kept alive for
    // the lifetime of the store.
    private val pinnedExternRefs = mutableListOf<ExternRef>()

    fun boot() {
        chasmBridgeRegisterDispatch { id, jsArgs -> dispatchClosure(id, jsArgs) }

        try {
            // Chasm's wasmJs backend carves guest linear memories out of this
            // module's own linear memory, so a memory allocator must be installed
            // before the first module is instantiated.
            withScopedMemoryAllocator { allocator ->
                globalMemoryAllocator = allocator
                runBoot()
            }
        } catch (t: Throwable) {
            logError("driver failed: ${t::class.simpleName}: ${t.message}")
            logError(t.stackTraceToString())
        }
    }

    private fun runBoot() {
        log("fetching guest wasm bytes")
        val bytes = Base64.decode(chasmGetGuestWasmBase64())
        log("guest wasm: ${bytes.size} bytes")

        store = io.github.charlietap.chasm.embedding.store()

        log("decoding module")
        val decoded = when (val result = module(bytes)) {
            is ChasmResult.Error -> {
                logError("decode failed: ${result.error}")
                return
            }
            is ChasmResult.Success -> result.result
        }
        guestModule = decoded

        val functionImports = guestModule.imports.count { it.type is ExternalType.Function }
        val globalImports = guestModule.imports.count { it.type is ExternalType.Global }
        val memoryImports = guestModule.imports.count { it.type is ExternalType.Memory }
        val tagImports = guestModule.imports.count { it.type is ExternalType.Tag }
        val tableImports = guestModule.imports.count { it.type is ExternalType.Table }
        log(
            "decoded: ${guestModule.imports.size} imports " +
                "(functions=$functionImports globals=$globalImports memories=$memoryImports tags=$tagImports tables=$tableImports), " +
                "${guestModule.exports.size} exports: ${guestModule.exports.joinToString { it.name }}",
        )

        log("validating module")
        when (val validated = validate(guestModule)) {
            is ChasmResult.Error -> {
                logError("validation failed: ${validated.error}")
            }
            is ChasmResult.Success -> guestModule = validated.result
        }

        allocateBridgeInvoker()

        log("building ${guestModule.imports.size} import bridges")
        val imports = buildImports()
        log("instantiating guest in chasm")
        val instantiated = when (val result = instance(store, guestModule, imports)) {
            is ChasmResult.Error -> {
                logError("instantiation failed: ${result.error}")
                return
            }
            is ChasmResult.Success -> result.result
        }
        guestInstance = instantiated

        log("invoking _start")
        when (val result = invoke(store, guestInstance, "_start")) {
            is ChasmResult.Error -> {
                logError("_start failed: ${result.error}")
                result.error.trap?.let { logError(it.toString()) }
            }
            is ChasmResult.Success -> log("_start returned ${result.result} result values")
        }
    }

    // -----------------------------------------------------------------------
    // Import construction (introspection-driven)
    // -----------------------------------------------------------------------

    private fun buildImports(): List<Import> {
        val imports = mutableListOf<Import>()
        for (definition in guestModule.imports) {
            when (val type = definition.type) {
                is ExternalType.Function -> {
                    val hostFunction = hostFunctionFor(definition.moduleName, definition.entityName, type.functionType)
                    imports.add(
                        Import(
                            definition.moduleName,
                            definition.entityName,
                            function(store, type.functionType, hostFunction),
                        ),
                    )
                }

                is ExternalType.Memory -> {
                    memoryImportIndex = definition.index.index
                    imports.add(Import(definition.moduleName, definition.entityName, memory(store, type.memoryType)))
                }

                is ExternalType.Tag -> {
                    tagImportIndex = definition.index.index
                    imports.add(Import(definition.moduleName, definition.entityName, tag(store, type.tagType)))
                }

                is ExternalType.Global -> {
                    val jsValue = if (definition.moduleName == "'") {
                        // Imported string constants: the value IS the import name.
                        chasmStringConstant(definition.entityName)
                    } else {
                        // e.g. intrinsics.memory: a JS WebAssembly.Memory object passed to glue code.
                        chasmIntrinsicGlobal(definition.entityName)
                    }
                    if (jsValue == null) {
                        logError("unsupported global import ${definition.moduleName}.${definition.entityName}")
                        continue
                    }
                    val externRef = when (val created = createExternRef(store, jsValue)) {
                        is ChasmResult.Error -> {
                            logError("global externref failed for ${definition.entityName}: ${created.error}")
                            continue
                        }
                        is ChasmResult.Success -> created.result
                    }
                    pinnedExternRefs.add(externRef)
                    val value: ExecutionValue = when (val asValue = externRef.asValue()) {
                        is ChasmResult.Error -> {
                            logError("global value failed for ${definition.entityName}: ${asValue.error}")
                            continue
                        }
                        is ChasmResult.Success -> asValue.result
                    }
                    imports.add(Import(definition.moduleName, definition.entityName, global(store, type.globalType, value)))
                }

                is ExternalType.Table -> logError("unsupported table import ${definition.moduleName}.${definition.entityName}")
            }
        }
        return imports
    }

    private fun hostFunctionFor(moduleName: String, entityName: String, type: FunctionType): HostFunction {
        // A few glue functions touch the guest's linear memory or GC heap and
        // cannot be forwarded to JS as-is; they are implemented against chasm.
        if (moduleName == "wasm:js-string") {
            when (entityName) {
                "fromCharCodeArray" -> return fromCharCodeArray()
                "intoCharCodeArray" -> return intoCharCodeArray()
            }
        }
        if (moduleName == "js_code" && entityName == "org.jetbrains.compose.resources.copyArrayBufferToWasmMemory") {
            return copyArrayBufferToWasmMemory()
        }
        return forwarder(moduleName, entityName, type)
    }

    // -----------------------------------------------------------------------
    // Generic JS forwarder
    // -----------------------------------------------------------------------

    private fun forwarder(moduleName: String, entityName: String, type: FunctionType): HostFunction {
        val jsFn = chasmGetGlueFunction(moduleName, entityName)
        if (jsFn == null) {
            logError("no glue function for $moduleName.$entityName")
        }
        val paramTypes = type.params.types
        val resultTypes = type.results.types

        return object : HostFunction {
            context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
            override fun invoke(parameters: HostParameters, results: HostResults) {
                if (jsFn == null) {
                    for (i in resultTypes.indices) results.writeRawReference(i, nullExternRaw())
                    return
                }

                if (traceCalls) {
                    log(">> $moduleName.$entityName")
                }

                val jsArgs = chasmMkArgs()
                for (i in paramTypes.indices) {
                    when (val valueType = paramTypes[i]) {
                        is ValueType.Number -> when (valueType.numberType) {
                            NumberType.I32 -> chasmPushI32(jsArgs, parameters.readI32(i))
                            NumberType.I64 -> chasmPushI64(jsArgs, parameters.readI64(i).toString())
                            NumberType.F32 -> chasmPushF64(jsArgs, parameters.readF32(i).toDouble())
                            NumberType.F64 -> chasmPushF64(jsArgs, parameters.readF64(i))
                        }

                        is ValueType.Reference -> {
                            val raw = parameters.readRawReference(i)
                            val js = rawToJs(raw)
                            if (js == null) chasmPushNull(jsArgs) else chasmPushAny(jsArgs, js)
                        }

                        else -> chasmPushNull(jsArgs)
                    }
                }

                val callResult = chasmCall(jsFn, jsArgs)
                if (!chasmCallOk(callResult)) {
                    val thrown = chasmCallThrown(callResult)
                    logError("js call $moduleName.$entityName threw: ${chasmAsString(thrown)}")
                    raiseGuestException(thrown)
                }

                val value = chasmCallValue(callResult)
                for (i in resultTypes.indices) {
                    when (val valueType = resultTypes[i]) {
                        is ValueType.Number -> when (valueType.numberType) {
                            NumberType.I32 -> results.writeI32(i, chasmAsInt(value))
                            NumberType.I64 -> results.writeI64(i, chasmAsLong(value).toLong())
                            NumberType.F32 -> results.writeF32(i, chasmAsDouble(value).toFloat())
                            NumberType.F64 -> results.writeF64(i, chasmAsDouble(value))
                        }

                        is ValueType.Reference -> {
                            val raw = jsToRaw(value, valueType.referenceType.heapType)
                            if (traceValues) {
                                log("   << $moduleName.$entityName result[$i] raw=0x${raw.toString(16)}")
                            }
                            results.writeRawReference(i, raw)
                        }

                        else -> results.writeRawReference(i, nullExternRaw())
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Special glue: guest GC heap + linear memory access
    // -----------------------------------------------------------------------

    /** `wasm:js-string.fromCharCodeArray(array i16, start, end) -> externref` */
    private fun fromCharCodeArray(): HostFunction = object : HostFunction {
        context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
        override fun invoke(parameters: HostParameters, results: HostResults) {
            val arrayRef = parameters.readRawReference(0)
            val start = parameters.readI32(1)
            val end = parameters.readI32(2)
            val jsCodes = chasmMkArgs()
            withGc {
                for (i in start until end) {
                    chasmPushI32(jsCodes, readArrayElement(arrayRef, i).toInt() and 0xFFFF)
                }
            }
            val js = chasmStringFromCharCodes(jsCodes)
            results.writeRawReference(0, jsToRaw(js, AbstractHeapType.Extern))
        }
    }

    /** `wasm:js-string.intoCharCodeArray(externref string, array i16, start) -> i32` */
    private fun intoCharCodeArray(): HostFunction = object : HostFunction {
        context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
        override fun invoke(parameters: HostParameters, results: HostResults) {
            val stringRaw = parameters.readRawReference(0)
            val arrayRef = parameters.readRawReference(1)
            val start = parameters.readI32(2)
            val string: String = chasmAsString(withExterns { value(HostExternReference(stringRaw)) } as JsAny?)
            withGc {
                for (i in string.indices) {
                    writeArrayElement(arrayRef, start + i, string[i].code.toLong())
                }
            }
            results.writeI32(0, string.length)
        }
    }

    /** `js_code.org.jetbrains.compose.resources.copyArrayBufferToWasmMemory(...) -> ()` */
    private fun copyArrayBufferToWasmMemory(): HostFunction = object : HostFunction {
        context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
        override fun invoke(parameters: HostParameters, results: HostResults) {
            if (memoryImportIndex < 0) {
                logError("copyArrayBufferToWasmMemory: guest has no memory import")
                return
            }
            val buffer = withExterns { value(HostExternReference(parameters.readRawReference(1))) } as JsAny?
            val pointer = parameters.readI32(2)
            val bytes = Base64.decode(chasmArrayBufferBase64(buffer))
            withMemory(memoryImportIndex) {
                write(pointer, bytes)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Guest exceptions from JS
    // -----------------------------------------------------------------------

    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun raiseGuestException(jsError: JsAny?): Nothing {
        if (tagImportIndex < 0) {
            throw HostFunctionException("JS exception thrown but the guest has no imported tag: $jsError")
        }
        val hostTag: HostTag = resources.tag(module, ModuleIndex.TagIndex(tagImportIndex))
        val externRaw = withExterns { create(jsError!!) }.raw
        withExceptions {
            val exception = create(hostTag, longArrayOf(externRaw), 0)
            raise(exception)
        }
    }

    // -----------------------------------------------------------------------
    // Value translation: chasm raw references <-> JS values (host context)
    // -----------------------------------------------------------------------

    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun rawToJs(raw: HostReference): JsAny? {
        return when (raw and RV_TYPE_MASK) {
            RV_NULL -> null
            RV_I31 -> chasmIntToJs((raw shr RV_SHIFT_BITS).toInt())
            RV_STRUCT, RV_ARRAY, RV_EXCEPTION -> ensureProxy(raw)
            RV_FUNCTION -> ensureClosure(raw)
            RV_HOST -> withExterns { value(HostExternReference(raw)) } as JsAny?
            RV_EXTERN -> externWrappedToJs(raw)
            else -> null
        }
    }

    /** Decodes an extern-wrapped reference: either a host value or an externalized guest reference. */
    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun externWrappedToJs(raw: HostReference): JsAny? {
        val externRef = HostExternReference(raw)
        return when (withExterns { kind(externRef) }) {
            HostExternKind.NULL -> null
            HostExternKind.HOST_VALUE -> withExterns { value(externRef) } as JsAny?
            HostExternKind.EXTERNALIZED_REFERENCE -> {
                val inner = withExterns { externalizedReference(externRef) }
                when (inner and RV_TYPE_MASK) {
                    RV_STRUCT, RV_ARRAY, RV_EXCEPTION -> ensureProxy(inner)
                    RV_FUNCTION -> ensureClosure(inner)
                    RV_I31 -> chasmIntToJs((inner shr RV_SHIFT_BITS).toInt())
                    else -> withExterns { value(HostExternReference(inner)) } as JsAny?
                }
            }
            else -> null
        }
    }

    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun jsToRaw(js: JsAny?, heapType: HeapType): HostReference {
        if (js == null || chasmIsNullOrUndefined(js)) {
            return ReferenceValueEncoder(ReferenceValue.Null(heapType))
        }
        val proxyId = chasmProxyId(js)
        if (proxyId != 0) {
            val inner = proxyRaw[proxyId] ?: return ReferenceValueEncoder(ReferenceValue.Null(heapType))
            return guestRefForHeapType(inner, heapType)
        }
        val closureId = chasmClosureId(js)
        if (closureId != 0) {
            val inner = closureRaw[closureId] ?: return ReferenceValueEncoder(ReferenceValue.Null(heapType))
            return guestRefForHeapType(inner, heapType)
        }
        if (heapType is AbstractHeapType.Func) {
            logError("funcref-typed result received a foreign JS function; not bridged")
        }
        return withExterns { create(js) }.raw
    }

    /**
     * A JS value representing a guest GC reference crosses back as the bare
     * reference for GC-typed slots, but must be extern-wrapped (extern.convert_any)
     * for externref-typed slots.
     */
    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun guestRefForHeapType(inner: HostReference, heapType: HeapType): HostReference {
        return if (heapType is AbstractHeapType.Extern || heapType is AbstractHeapType.NoExtern) {
            withExterns { externalize(inner) }.raw
        } else {
            inner
        }
    }

    /** Returns a stable identity proxy object in JS for a guest GC reference. */
    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun ensureProxy(raw: HostReference): JsAny? {
        proxyIdByRaw[raw]?.let { return proxyJs[it] }
        val id = nextId++
        proxyRaw[id] = raw
        withReferences { retain(raw) }
        proxyIdByRaw[raw] = id
        val js = chasmMakeProxy(id)
        proxyJs[id] = js
        return js
    }

    /** Returns a JS callable that re-enters the interpreter for a guest funcref. */
    context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
    private fun ensureClosure(raw: HostReference): JsAny? {
        val id = nextId++
        val address = raw.toFunctionAddress()
        closureRaw[id] = raw
        withReferences { retain(raw) }
        closureAddress[id] = address
        closureType[id] = runtimeStore.function(address).functionType
        val js = chasmMakeClosure(id)
        closureJs[id] = js
        if (traceCalls) {
            log("   registered closure id=$id address=${address.address} type=${closureType[id]!!.params.types.size}p/${closureType[id]!!.results.types.size}r")
        }
        return js
    }

    // -----------------------------------------------------------------------
    // Re-entry: the browser calls a guest funcref through the dispatch lambda
    // -----------------------------------------------------------------------

    private fun dispatchClosure(id: Int, jsArgs: JsAny?): JsAny? {
        val address = bridgeInvokerAddress ?: return null
        if (closureAddress[id] == null) {
            logError("dispatch of unknown closure id=$id (registered=${closureAddress.size}, nextId=$nextId)")
        }
        val jsArgsValue: ExecutionValue = when (val created = createExternRef(store, jsArgs)) {
            is ChasmResult.Error -> return null
            is ChasmResult.Success -> when (val asValue = created.result.asValue()) {
                is ChasmResult.Error -> return null
                is ChasmResult.Success -> asValue.result
            }
        }
        val result = try {
            FunctionInvoker(
                runtimeConfig,
                runtimeStore,
                guestRuntimeInstance,
                address,
                listOf(NumberValue.I32(id), jsArgsValue),
            )
        } catch (t: Throwable) {
            logError("closure $id re-entry threw: ${t::class.simpleName}: ${(t as? io.github.charlietap.chasm.runtime.exception.InvocationException)?.error ?: t.message}")
            return null
        }
        return result.fold(
            success = { chasmTakeDispatchResult() },
            failure = {
                logError("closure $id invocation failed")
                null
            },
        )
    }

    /**
     * The bridge invoker host function: given (closureId, jsArgsArray), it
     * marshals the JS arguments into chasm values, invokes the guest funcref
     * through a nested [FunctionInvoker] call, and hands the marshaled JS
     * results back via [chasmSetDispatchResult].
     */
    private fun allocateBridgeInvoker() {
        val type = FunctionType(
            ResultType(
                listOf(
                    ValueType.Number(NumberType.I32),
                    ValueType.Reference(ReferenceType.RefNull(AbstractHeapType.Extern)),
                ),
            ),
            ResultType(listOf(ValueType.Reference(ReferenceType.RefNull(AbstractHeapType.Extern)))),
        )
        val hostFunction = object : HostFunction {
            context(stack: HostStack, module: HostModuleInstance, resources: HostResources)
            override fun invoke(parameters: HostParameters, results: HostResults) {
                // read parameters first: the parameter and result ranges may overlap,
                // so writing the result slot before reading clobbers the id parameter.
                val id = parameters.readI32(0)
                val argsRaw = parameters.readRawReference(1)

                // the declared externref result is unused (results are handed over
                // through chasmSetDispatchResult); write a valid null externref so
                // the host-function epilogue can decode it.
                results.writeRawReference(0, nullExternRaw())
                chasmSetDispatchResult(null)
                val address = closureAddress[id]
                val closureFunctionType = closureType[id]
                if (address == null || closureFunctionType == null) {
                    logError("dispatch of unknown closure id=$id (registered=${closureAddress.size}, nextId=$nextId)")
                    return
                }
                val jsArgs: JsAny? = if ((argsRaw and RV_TYPE_MASK) == RV_NULL) {
                    null
                } else {
                    withExterns { value(HostExternReference(argsRaw)) } as JsAny?
                }

                val paramTypes = closureFunctionType.params.types
                val values = ArrayList<ExecutionValue>(paramTypes.size)
                val argCount = if (jsArgs == null) 0 else chasmArrayLength(jsArgs)
                for (i in paramTypes.indices) {
                    if (i >= argCount) {
                        values += ReferenceValue.Null(AbstractHeapType.Extern)
                        continue
                    }
                    val element = chasmArrayAt(jsArgs, i)
                    when (val valueType = paramTypes[i]) {
                        is ValueType.Number -> when (valueType.numberType) {
                            NumberType.I32 -> values += NumberValue.I32(chasmAsInt(element))
                            NumberType.I64 -> values += NumberValue.I64(chasmAsLong(element).toLong())
                            NumberType.F32 -> values += NumberValue.F32(chasmAsDouble(element).toFloat())
                            NumberType.F64 -> values += NumberValue.F64(chasmAsDouble(element))
                        }

                        is ValueType.Reference -> {
                            val heapType = valueType.referenceType.heapType
                            values += ReferenceValueDecoder(jsToRaw(element, heapType))
                        }

                        else -> values += ReferenceValue.Null(AbstractHeapType.Extern)
                    }
                }

                val invocation: Result<List<ExecutionValue>, io.github.charlietap.chasm.runtime.error.InvocationError> =
                    try {
                        FunctionInvoker(runtimeConfig, runtimeStore, guestRuntimeInstance, address, values)
                    } catch (t: Throwable) {
                        logError(
                            "closure $id guest threw: ${t::class.simpleName}: " +
                                "${(t as? io.github.charlietap.chasm.runtime.exception.InvocationException)?.error ?: t.message}",
                        )
                        logError(
                            "closure $id params=" + paramTypes.joinToString { it::class.simpleName ?: "?" } +
                                " values=" + values.joinToString { v ->
                                    when (v) {
                                        is NumberValue.I32 -> "i32(${v.value})"
                                        is NumberValue.I64 -> "i64(${v.value})"
                                        is NumberValue.F32 -> "f32(${v.value})"
                                        is NumberValue.F64 -> "f64(${v.value})"
                                        is ReferenceValue -> "ref(0x${v.toLongFromBoxed().toString(16)})"
                                        else -> "?"
                                    }
                                } +
                                " results=" + closureFunctionType.results.types.joinToString { it::class.simpleName ?: "?" },
                        )
                        return
                    }
                invocation.fold(
                    success = { executedValues ->
                        val jsResult = chasmMkArgs()
                        val resultTypes = closureFunctionType.results.types
                        for (i in resultTypes.indices) {
                            if (i >= executedValues.size) continue
                            val value: ExecutionValue = executedValues[i]
                            when (val valueType = resultTypes[i]) {
                                is ValueType.Number -> when (valueType.numberType) {
                                    NumberType.I32 -> chasmPushI32(jsResult, (value as NumberValue.I32).value)
                                    NumberType.I64 -> chasmPushI64(jsResult, (value as NumberValue.I64).value.toString())
                                    NumberType.F32 -> chasmPushF64(jsResult, (value as NumberValue.F32).value.toDouble())
                                    NumberType.F64 -> chasmPushF64(jsResult, (value as NumberValue.F64).value)
                                }

                                is ValueType.Reference -> {
                                    val raw = value.toLongFromBoxed()
                                    when (raw and RV_TYPE_MASK) {
                                        RV_NULL -> chasmPushNull(jsResult)
                                        RV_I31 -> chasmPushI32(jsResult, (raw shr RV_SHIFT_BITS).toInt())
                                        RV_FUNCTION -> {
                                            val js = ensureClosure(raw)
                                            if (js == null) chasmPushNull(jsResult) else chasmPushAny(jsResult, js)
                                        }
                                        RV_STRUCT, RV_ARRAY, RV_EXCEPTION -> {
                                            val js = ensureProxy(raw)
                                            if (js == null) chasmPushNull(jsResult) else chasmPushAny(jsResult, js)
                                        }
                                        else -> {
                                            val js = externWrappedToJs(raw)
                                            if (js == null) chasmPushNull(jsResult) else chasmPushAny(jsResult, js)
                                        }
                                    }
                                }

                                else -> chasmPushNull(jsResult)
                            }
                        }
                        chasmSetDispatchResult(jsResult)
                    },
                    failure = { error ->
                        logError("closure $id guest execution failed: $error")
                    },
                )
            }
        }
        val reference = HostFunctionAllocator(runtimeStore, type, hostFunction)
        bridgeInvokerAddress = reference.address
    }

    // -----------------------------------------------------------------------
    // Logging
    // -----------------------------------------------------------------------

    private fun nullExternRaw(): HostReference = ReferenceValueEncoder(ReferenceValue.Null(AbstractHeapType.Extern))

    private fun log(message: String) = chasmLog(message)
    private fun logError(message: String) = chasmLogError(message)

    private companion object {
        private const val traceCalls = false
        private const val traceValues = false
    }
}
