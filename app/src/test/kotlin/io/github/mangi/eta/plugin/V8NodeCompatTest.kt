package io.github.mangi.eta.plugin

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V8NodeCompatTest {
    @Test
    fun preludeProvidesNodeGlobalsBuiltinsAndExplicitUnsupportedHints() {
        val prelude = V8NodeCompat.PRELUDE
        listOf(
            "root.process = process;",
            "root.Buffer = Buffer;",
            "root.fetch = fetch;",
            "root.Headers = EtaHeaders;",
            "root.Response = EtaResponse;",
            "root.AbortController = AbortController;",
            "timers/promises",
            "crypto: true",
            "packageExports: true",
            "createHash: function",
            "createHmac: function",
            "pbkdf2Sync: function",
            "timingSafeEqual: function",
            "ERR_CRYPTO_RANDOM_UNAVAILABLE",
            "ERR_PACKAGE_PATH_NOT_EXPORTED",
            "ERR_INVALID_PACKAGE_TARGET",
            "__etaDynamicImport",
            "__etaImportMeta",
            "etaSha512",
            "timersPromisesModule",
            "root.require = createRequire(\"__entry__.js\");",
            "__etaSetModules",
            "package.json",
            "localRequire.resolve",
            "__etaTransformEsm",
            "__etaDefault",
            "__etaExportStar",
            "ERR_ESM_TRANSFORM_FAILED",
            "esm: true",
            "__etaNodeCompat",
            "string_decoder",
            "URLSearchParams",
            "ERR_NODE_BUILTIN_UNSUPPORTED",
            "MODULE_NOT_FOUND",
            "syncOnly: false",
            "asyncPump: true",
            "fetch: true",
            "AbortSignal.timeout",
            "HTTP request failed",
            "__etaAsyncStep",
            "queueMicrotask",
            "setTimeout",
            "__etaFormatError",
            "__etaSafeStringify",
        ).forEach { marker -> assertTrue("missing $marker", prelude.contains(marker)) }
        assertFalse(prelude.contains("child_process: function"))
    }

    @Test
    fun wrapperAddsCommonJsExportsAndKeepsLegacyReturnScripts() {
        val raw = "return JSON.stringify({ ok: true })"
        val wrapped = V8NodeCompat.wrapScript(raw)
        assertTrue(wrapped.contains("var module={exports:{}};"))
        assertTrue(wrapped.contains("var exports=module.exports;"))
        assertTrue(wrapped.contains("var __filename='__entry__.js';"))
        assertTrue(wrapped.contains("var __dirname='.';"))
        assertTrue(wrapped.contains("var __etaResult=eval(" + JSONObject.quote(raw) + ");"))
        assertTrue(wrapped.contains("__etaResult=module.exports;"))
        assertTrue(wrapped.contains("__etaResult=__etaResult(typeof args==='undefined'?{}:args)"))
        assertTrue(wrapped.contains("return __etaFinish(__etaResult);"))
    }

    @Test
    fun wrapperEscapesQuotesAndNewlinesInScripts() {
        val raw = "var s = \"a\\n'b\"; module.exports = { s: s };"
        val wrapped = V8NodeCompat.wrapScript(raw)
        assertTrue(wrapped.contains("eval(" + JSONObject.quote(raw) + ")"))
        assertFalse(wrapped.contains("eval(\"var s = \"a"))
    }
}
