package com.maheshtechnicals.mitoolplus.core

/** What kind of file a download is. Drives labels, icons and the action offered once it is done. */
enum class DlKind(val label: String) {
    FASTBOOT("Fastboot ROM"),
    RECOVERY_ROM("Recovery ROM"),
    CUSTOM_RECOVERY("Custom Recovery"),
    ROOT_MANAGER("Root Manager"),
    MODULE("Module")
}

/** One downloadable file from any of the Download Hub catalogs. */
data class DlItem(
    val id: String,
    val kind: DlKind,
    /** Device name or app name. */
    val title: String,
    /** Codename for devices, "owner/repo" for root managers. */
    val subtitle: String,
    val version: String,
    /** Stable / Weekly / Beta / Pre-release ... */
    val channel: String,
    val android: String = "",
    /** Where it comes from: Xiaomi, TWRP, OrangeFox, PBRP, GitHub. */
    val source: String = "",
    val date: String = "",
    /** 0 when the catalog does not know the size yet. */
    val sizeBytes: Long = 0,
    val md5: String = "",
    val sha256: String = "",
    val link: String,
    val fileName: String,
    /** Some hosts (dl.twrp.me) only serve files when a Referer header is sent. */
    val referer: String? = null,
    /** Sub-folder of the download directory. Keeps same-named files (many modules ship `v1_1.zip`) from overwriting each other. */
    val subDir: String = ""
) {
    val fileType: String get() = fileName.substringAfterLast('.', "").lowercase()
    val isRom: Boolean get() = kind == DlKind.FASTBOOT || kind == DlKind.RECOVERY_ROM
    val isApk: Boolean get() = fileType == "apk"
}

fun MiRom.toItem() = DlItem(
    id = id, kind = if (isRecovery) DlKind.RECOVERY_ROM else DlKind.FASTBOOT,
    title = name, subtitle = codename, version = version, channel = branch, android = android,
    source = "Xiaomi", date = date, sizeBytes = sizeBytes, md5 = md5, link = link, fileName = fileName
)
