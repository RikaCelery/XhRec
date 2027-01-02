package github.rikacelery.v3.postprocessors

import java.io.File

/** Move every `input.<extension>` sidecar next to [dest], preserving the extension. */
internal fun moveAttachmentFiles(input: File, dest: File) {
    val prefix = input.name + "."
    input.parentFile?.listFiles()?.forEach { sidecar ->
        if (!sidecar.isFile || !sidecar.name.startsWith(prefix) || sidecar.name.length <= prefix.length) return@forEach
        val suffix = sidecar.name.removePrefix(prefix)
        val target = File(dest.parentFile, dest.name + "." + suffix)
        if (sidecar.absoluteFile.normalize() == target.absoluteFile.normalize()) return@forEach
        target.parentFile?.mkdirs()
        sidecar.copyTo(target, overwrite = true)
        sidecar.delete()
    }
}
