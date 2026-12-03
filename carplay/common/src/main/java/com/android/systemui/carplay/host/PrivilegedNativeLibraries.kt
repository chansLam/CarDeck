package com.android.systemui.carplay.host

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * KitKat does not unpack JNI for a privileged system app, and on boot it deletes whatever was
 * left in the app lib directory. Wired CarPlay then dies on the first `loadLibrary` even though
 * USB permission was granted silently. The libraries stay inside the apk under `lib/<abi>`,
 * so copy the device ABI back before any native class is initialized. The head unit is
 * armeabi-v7a; the API 19 AVD is x86, and extracting the ARM Conscrypt library there makes
 * TLS fall back to the platform OpenSSL that cannot speak TLS 1.2.
 */
object PrivilegedNativeLibraries {
    private const val TAG = "DiPlay-NativeLibs"
    private const val ABI_PREFIX = "lib/armeabi-v7a/"

    /** File name of an armeabi-v7a library entry, or null when [entryName] is not one. */
    fun libraryFileName(entryName: String): String? = libraryFileName(entryName, ABI_PREFIX)

    /** File name of a flat library under [abiPrefix], or null when [entryName] is not one. */
    fun libraryFileName(entryName: String, abiPrefix: String): String? {
        if (!entryName.startsWith(abiPrefix) || !entryName.endsWith(".so")) return null
        val name = entryName.substring(abiPrefix.length)
        if (name.isEmpty() || name.contains('/')) return null
        return name
    }

    /**
     * `lib/<abi>/` for this process. x86 / x86_64 must win on the AVD; unknown values stay on
     * the head-unit ABI.
     */
    fun abiPrefixFor(primaryAbi: String?, secondaryAbi: String?): String {
        for (abi in listOf(primaryAbi, secondaryAbi)) {
            if (abi == "x86" || abi == "x86_64" || abi == "armeabi-v7a" || abi == "arm64-v8a") {
                return "lib/$abi/"
            }
        }
        return ABI_PREFIX
    }

    /**
     * Copies armeabi-v7a libraries from [apk] into [destDir]. Existing files of the same length
     * are left in place. Returns how many libraries are present afterwards.
     */
    fun extractFromApk(apk: File, destDir: File): Int = extractFromApk(apk, destDir, ABI_PREFIX)

    fun extractFromApk(apk: File, destDir: File, abiPrefix: String): Int {
        if (!apk.isFile) return 0
        if (!destDir.isDirectory && !destDir.mkdirs()) return 0
        if (!destDir.canWrite()) return 0
        var count = 0
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = libraryFileName(entry.name, abiPrefix) ?: continue
                val target = File(destDir, name)
                if (target.isFile && target.length() == entry.size) {
                    count++
                    continue
                }
                val tmp = File(destDir, "$name.tmp")
                try {
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    }
                    if (target.exists() && !target.delete()) {
                        tmp.delete()
                        continue
                    }
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        continue
                    }
                    target.setReadable(true, false)
                    count++
                } catch (error: Throwable) {
                    tmp.delete()
                    Log.w(TAG, "failed to extract $name: ${error.message}")
                }
            }
        }
        return count
    }

    /**
     * Makes sure this process can `loadLibrary` the apk's JNI. Writes into the app lib directory
     * when that directory is writable; otherwise extracts beside the app data and adds that
     * directory to the class loader search path.
     */
    fun ensure(context: Context) {
        val apkPath = context.applicationInfo.sourceDir ?: return
        val preferred = context.applicationInfo.nativeLibraryDir?.let { File(it) }
        val writablePreferred = preferred != null &&
            !preferred.path.startsWith("/system") &&
            (preferred.isDirectory || preferred.mkdirs()) &&
            preferred.canWrite()
        val dest = if (writablePreferred) preferred!! else context.getDir("nativelib", Context.MODE_PRIVATE)
        val abiPrefix = abiPrefixFor(android.os.Build.CPU_ABI, android.os.Build.CPU_ABI2)
        val count = try {
            val extracted = extractFromApk(File(apkPath), dest, abiPrefix)
            if (extracted == 0 && abiPrefix != ABI_PREFIX) {
                extractFromApk(File(apkPath), dest, ABI_PREFIX)
            } else {
                extracted
            }
        } catch (error: Throwable) {
            Log.w(TAG, "native library restore failed: ${error.message}")
            return
        }
        if (count == 0) {
            Log.w(TAG, "no $abiPrefix libraries in $apkPath")
            return
        }
        Log.i(TAG, "native libs ready abi=$abiPrefix count=$count dir=${dest.path}")
        if (!writablePreferred) {
            try {
                prependSearchPath(context.classLoader, dest)
            } catch (error: Throwable) {
                Log.w(TAG, "could not add native search path ${dest.path}: ${error.message}")
            }
        }
    }

    private fun prependSearchPath(classLoader: ClassLoader, dir: File) {
        val base = Class.forName("dalvik.system.BaseDexClassLoader")
        val pathListField = base.getDeclaredField("pathList")
        pathListField.isAccessible = true
        val pathList = pathListField.get(classLoader) ?: return
        val dirsField = pathList.javaClass.getDeclaredField("nativeLibraryDirectories")
        dirsField.isAccessible = true
        val current = (dirsField.get(pathList) as? Array<*>)?.filterIsInstance<File>().orEmpty()
        if (current.any { it.path == dir.path }) return
        dirsField.set(pathList, arrayOf(dir, *current.toTypedArray()))
    }
}
