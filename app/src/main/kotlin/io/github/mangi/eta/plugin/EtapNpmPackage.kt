package io.github.mangi.eta.plugin

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

internal data class EtapNpmPackageReference(
    val registry: String,
    val packageName: String,
    val version: String,
    val entryPath: String,
) {
    fun canonicalReference(): String = buildString {
        append("npm+https://")
        append(URI(registry).host)
        append("/")
        append(encode(packageName))
        append("/")
        append(version)
        append("?entry=")
        append(encode(entryPath))
    }

    companion object {
        private val PACKAGE = Regex("^(?:@[A-Za-z0-9._-]+/)?[A-Za-z0-9._~-]+$")
        private val VERSION = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$")
        private val ENTRY = Regex("^[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*\\.etap$")

        fun parse(reference: String): EtapNpmPackageReference {
            val uri = URI(reference)
            require(uri.scheme == "npm+https" && uri.rawUserInfo == null && uri.rawFragment == null) {
                "ETAP_NPM_REFERENCE_INVALID"
            }
            val host = requireNotNull(uri.host) { "ETAP_NPM_REFERENCE_INVALID" }
            val registry = "https://$host${if (uri.port == -1) "" else ":${uri.port}"}"
            val segments = uri.rawPath.orEmpty().trim('/').split('/')
            require(segments.size == 2) { "ETAP_NPM_REFERENCE_INVALID" }
            val packageName = decode(segments[0])
            val version = decode(segments[1])
            val query = uri.rawQuery.orEmpty().split('&').singleOrNull { it.startsWith("entry=") }
                ?: error("ETAP_NPM_ENTRY_REQUIRED")
            val entryPath = decode(query.removePrefix("entry="))
            require(PACKAGE.matches(packageName) && VERSION.matches(version) && ENTRY.matches(entryPath) &&
                entryPath.split('/').none { it == "." || it == ".." }) {
                "ETAP_NPM_REFERENCE_INVALID"
            }
            return EtapNpmPackageReference(registry, packageName, version, entryPath)
        }

        private fun encode(value: String): String = java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
        private fun decode(value: String): String = URLDecoder.decode(value, StandardCharsets.UTF_8)
    }
}
