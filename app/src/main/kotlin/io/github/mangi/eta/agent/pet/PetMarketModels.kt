package io.github.mangi.eta.agent.pet

import kotlinx.serialization.Serializable

/** Normalized license class used by the pet market filter. */
enum class PetLicenseClass(val id: String) {
    OPEN("open"),
    UNLICENSED("unlicensed"),
    NONCOMMERCIAL("noncommercial"),
    PERMISSION_REQUIRED("permission_required"),
    ;

    companion object {
        fun fromId(id: String?): PetLicenseClass =
            entries.firstOrNull { it.id == id } ?: UNLICENSED
    }
}

object PetLicensePolicy {
    /**
     * Keep the original license text for display, and derive a conservative class.
     *
     * No license metadata is kept as UNLICENSED (the product default is to allow it for
     * personal, on-demand use). Explicit permission-only / all-rights-reserved text is
     * classified as PERMISSION_REQUIRED and filtered by default.
     */
    fun classify(raw: String?, description: String? = null, provenanceRisk: String? = null): PetLicenseClass {
        val text = raw?.trim().orEmpty()
        val lower = text.lowercase()
        val desc = description?.trim().orEmpty().lowercase()
        val risk = provenanceRisk?.trim().orEmpty().lowercase()

        if (text.isNotEmpty()) {
            // 明确“无需授权 / 公共领域 / CC0”优先放行，避免“授权”二字被误判成需作者授权。
            val explicitPermissive = text.contains("无需授权") ||
                text.contains("不需要授权") ||
                text.contains("无需作者授权") ||
                lower.contains("no permission required") ||
                lower.contains("without permission") ||
                lower.contains("permission not required") ||
                lower.contains("free to use") ||
                lower.contains("public domain") ||
                lower.contains("unlicense") ||
                lower.contains("cc0")
            if (explicitPermissive) return PetLicenseClass.OPEN

            if (lower.contains("licenseref-author-permission") ||
                lower.contains("author permission") ||
                lower.contains("author-permission") ||
                lower.contains("permission required") ||
                lower.contains("all rights reserved") ||
                lower.contains("all-rights-reserved") ||
                text.contains("作者授权") ||
                text.contains("需作者授权") ||
                text.contains("需联系作者") ||
                text.contains("保留所有权利") ||
                text.contains("保留权利") ||
                text.contains("未经授权") ||
                text.contains("授权")
            ) return PetLicenseClass.PERMISSION_REQUIRED

            if (lower.contains("cc-by-nc") ||
                lower.contains("cc by-nc") ||
                lower.contains("noncommercial") ||
                lower.contains("non-commercial") ||
                lower.contains("non commercial") ||
                lower.contains("personal use") ||
                lower.contains("not for commercial") ||
                text.contains("仅个人") ||
                text.contains("非商业") ||
                text.contains("非商用")
            ) return PetLicenseClass.NONCOMMERCIAL

            // 只有真正独立的 CC-BY / MIT / Apache / BSD 等宽松许可才归 OPEN；NC 已在上面拦截。
            if (Regex("(?i)(^|[^a-z])cc[- ]?by([^a-z]|$)").containsMatchIn(text) ||
                Regex("(?i)(^|[^a-z])mit([^a-z]|$)").containsMatchIn(text) ||
                lower.contains("licenseref-mit") ||
                Regex("(?i)(^|[^a-z])(apache|bsd)([^a-z]|$)").containsMatchIn(text) ||
                lower.contains("gpl") ||
                lower.contains("mpl") ||
                lower.contains("isc license")
            ) return PetLicenseClass.OPEN

            return PetLicenseClass.UNLICENSED
        }

        // Missing license field: inspect the description for explicit rights language.
        if (desc.contains("no permission required") ||
            desc.contains("无需授权") ||
            desc.contains("without permission")
        ) return PetLicenseClass.OPEN
        if (desc.contains("author permission") ||
            desc.contains("licenseref-author-permission") ||
            desc.contains("permission required") ||
            desc.contains("作者授权") ||
            desc.contains("需作者授权") ||
            desc.contains("需联系作者") ||
            desc.contains("all rights reserved") ||
            desc.contains("保留所有权利") ||
            desc.contains("未经授权")
        ) return PetLicenseClass.PERMISSION_REQUIRED
        if (desc.contains("non-commercial") ||
            desc.contains("noncommercial") ||
            desc.contains("non commercial") ||
            desc.contains("personal use") ||
            desc.contains("not for commercial") ||
            desc.contains("仅个人") ||
            desc.contains("非商用") ||
            desc.contains("非商业")
        ) return PetLicenseClass.NONCOMMERCIAL

        @Suppress("UNUSED_VARIABLE")
        val ignoredRisk = risk
        return PetLicenseClass.UNLICENSED
    }

    fun riskFlag(raw: String?, description: String?, provenanceRisk: String?): Boolean {
        val risk = provenanceRisk?.trim().orEmpty().lowercase()
        if (risk.isNotEmpty() && risk !in setOf("none", "false", "no", "0", "low", "null")) return true
        val desc = description?.trim().orEmpty().lowercase()
        return desc.contains("unofficial") ||
            desc.contains("fan-art") ||
            desc.contains("fan art") ||
            desc.contains("fanart") ||
            desc.contains("character rights") ||
            desc.contains("同人") ||
            desc.contains("非官方") ||
            desc.contains("未经授权")
    }

    fun riskNote(raw: String?, description: String?, provenanceRisk: String?): String {
        val risk = provenanceRisk?.trim().orEmpty()
        if (risk.isNotEmpty() && risk.lowercase() !in setOf("none", "false", "no", "0", "low", "null")) return risk
        val desc = description?.lowercase().orEmpty()
        return when {
            desc.contains("unofficial") || desc.contains("非官方") || desc.contains("同人") || desc.contains("fan-art") -> "疑似同人/非官方"
            desc.contains("character rights") -> "含角色版权声明"
            else -> ""
        }
    }
}

@Serializable
data class PetMarketSource(
    val id: String,
    val name: String,
    val kind: String,
    val url: String,
    val enabled: Boolean = true,
    val builtin: Boolean = false,
)

@Serializable
data class PetFilterSettings(
    val hidePermissionRequired: Boolean = true,
    val hideNoncommercial: Boolean = false,
    val hideUnlicensed: Boolean = false,
    val hideRisky: Boolean = false,
    val showFiltered: Boolean = false,
) {
    fun accepts(licenseClass: PetLicenseClass, risk: Boolean): Boolean {
        if (showFiltered) return true
        return when (licenseClass) {
            PetLicenseClass.PERMISSION_REQUIRED -> !hidePermissionRequired
            PetLicenseClass.NONCOMMERCIAL -> !hideNoncommercial
            PetLicenseClass.UNLICENSED -> !hideUnlicensed
            PetLicenseClass.OPEN -> true
        } && !(risk && hideRisky)
    }
}

@Serializable
data class InstalledPet(
    val id: String,
    val name: String,
    val author: String = "",
    val description: String = "",
    val licenseRaw: String = "",
    val licenseClass: String = PetLicenseClass.UNLICENSED.id,
    val sourceName: String = "",
    val risk: Boolean = false,
    val dir: String = "",
)

@Serializable
data class PetMarketItem(
    val key: String,
    val sourceId: String,
    val sourceName: String,
    val slug: String,
    val name: String,
    val author: String = "",
    val description: String = "",
    val licenseRaw: String = "",
    val licenseClass: String = PetLicenseClass.UNLICENSED.id,
    val risk: Boolean = false,
    val riskNote: String = "",
    val pageUrl: String = "",
    val imageUrl: String = "",
    val previewUrl: String = "",
    val downloadMode: String = "none",
    val downloadUrl: String = "",
    val petJsonUrl: String = "",
    val spriteUrl: String = "",
) {
    val license: PetLicenseClass get() = PetLicenseClass.fromId(licenseClass)
    val downloadable: Boolean get() = downloadMode != "none"
}

data class PetCatalogLoad(
    val items: List<PetMarketItem> = emptyList(),
    val errors: List<String> = emptyList(),
)
