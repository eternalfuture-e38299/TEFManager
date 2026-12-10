package eternal.future.tefmanager.utils

import eternal.future.tefmanager.Platform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI
import java.util.zip.ZipFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

internal object WindowsX64Patcher {
    const val GAME_NAME = "Terraria.x64.dll"
    const val LOADER_NAME = "tefloader.exe"
    const val SAVE_DIRECTORY = "Saves"
    private const val VERSION_FILE = "terraria-version.txt"
    private const val STEAM_HASH = "1add7f151fa644870a735ae86e68d1f019f296130d8e7c0a7ed3ecc7482dccbc"
    private val nativeLibraries = listOf(
        "SDL2.dll", "SDL2_image.dll", "FAudio.dll", "FNA3D.dll", "libtheorafile.dll",
        "libjpeg-9.dll", "libpng16-16.dll", "libtiff-5.dll", "libwebp-7.dll",
        "zlib1.dll", "nfd.dll"
    )

    const val KERNEL_NAME = "libtefkernel.windows.x86_64.dll"
    private const val FNA_HASH = "2492e30a5a5c9eca69ce22554d82e3848b469faadcbe541efbaabfa275de1709"

    fun prepare(game: File, fna: File?): File {
        check(Platform.isWindows && Platform.getArchitecture() == "x86_64") {
            "The x64 patch requires Windows x64."
        }
        val source = game.canonicalFile
        val sourceDir = source.parentFile
        val content = File(sourceDir, "Content")
        val nativeDir = fna?.canonicalFile?.parentFile?.parentFile?.parentFile?.resolve("Native/Windows")
        require(source.name.equals("Terraria.exe", ignoreCase = true) && source.isFile) {
            "Select the original Steam Windows Terraria.exe."
        }
        require(content.isDirectory && File(sourceDir, "OpenNAT.dll").isFile && File(sourceDir, "steam_appid.txt").isFile) {
            "The Terraria installation is incomplete."
        }
        require(fna == null || (nativeDir != null && matches(fna, FNA_HASH) && nativeLibraries.all { File(nativeDir, it).isFile })) {
            "Select the supported FNA.dll in tModLoader/Libraries/FNA/1.0.0 with its Windows native libraries."
        }

        val copies = File(Platform.getData("windows-x64").toString()).canonicalFile
        check(!copies.toPath().startsWith(sourceDir.toPath())) {
            "The manager's x64 data directory must be outside the Terraria installation."
        }
        Files.createDirectories(copies.toPath())
        // A checksum identifies the cached copy and never decides game compatibility.
        val sourceHash = sha256(source)
        val destination = File(copies, sourceHash)
        if (destination.exists()) {
            return File(destination, GAME_NAME).also {
                check(it.isFile && File(destination, LOADER_NAME).isFile && File(destination, SAVE_DIRECTORY).isDirectory) {
                    "The existing x64 copy is incomplete: $destination"
                }
                readVersion(it)
            }
        }

        val staging = Files.createTempDirectory(copies.toPath(), "terraria-").toFile()
        try {
            source.copyTo(File(staging, "Terraria.original.exe"))
            check(sha256(File(staging, "Terraria.original.exe")) == sourceHash) {
                "Terraria.exe changed during import. Try again once Steam finishes updating."
            }
            val contentRoot = content.toPath()
            val copyRoot = File(staging, "Content").toPath()
            Files.walk(contentRoot).use { paths ->
                paths.forEach { path ->
                    val target = copyRoot.resolve(contentRoot.relativize(path))
                    if (Files.isDirectory(path)) Files.createDirectories(target)
                    else Files.copy(path, target)
                }
            }
            for (name in listOf("OpenNAT.dll", "steam_appid.txt")) {
                File(sourceDir, name).copyTo(File(staging, name))
            }
            if (fna == null) {
                downloadFna(staging)
            } else {
                fna.copyTo(File(staging, "FNA.dll"))
                nativeLibraries.forEach { File(nativeDir, it).copyTo(File(staging, it)) }
            }
            downloadSteamApi(staging)

            val tools = File(staging, "patch-tools").apply { mkdir() }
            unpackTools(tools)
            unpackRuntime(tools)
            runPatcher(staging, tools)
            File(tools, "loader").listFiles()?.forEach { file ->
                file.copyTo(File(staging, file.name), overwrite = true)
            }
            check(File(staging, GAME_NAME).isFile && File(staging, LOADER_NAME).isFile) {
                "The x64 patch did not generate the game and TEFLoader."
            }
            readVersion(File(staging, GAME_NAME))
            val saves = File(staging, SAVE_DIRECTORY).apply { mkdir() }
            File(saves, "config.json").writeText(
                """{"WindowBorderless":false,"UseRazerRGB":false,"UseCorsairRGB":false,"UseLogitechRGB":false,"UseSteelSeriesRGB":false}"""
            )
            tools.deleteRecursively()
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return File(destination, GAME_NAME)
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    fun readVersion(game: File): String {
        val version = game.resolveSibling(VERSION_FILE).readText().trim()
        check(Regex("""1\.4\.6\.[0-9]+""").matches(version)) { "Invalid patched Terraria version: $version" }
        return version
    }

    private fun downloadFna(staging: File) {
        val url = "https://github.com/tModLoader/tModLoader/releases/download/v2026.10.3.1/tModLoader.zip"
        val archive = File(staging, "fna-release.zip")
        try {
            download(url, archive, "dea9c28d015997e2f6f4222f29112cf62d456d3be183b088421ef00bf30fd7d4")
            ZipFile(archive).use { zip ->
                for (name in listOf("FNA.dll") + nativeLibraries) {
                    val path = if (name == "FNA.dll") "Libraries/FNA/1.0.0/$name" else "Libraries/Native/Windows/$name"
                    val entry = checkNotNull(zip.getEntry(path)) { "Missing $path" }
                    zip.getInputStream(entry).use { input ->
                        File(staging, name).outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        } catch (error: Exception) {
            throw IllegalStateException("FNA download failed. Check your GitHub connection and retry. ${error.message}", error)
        } finally {
            archive.delete()
        }
    }

    private fun downloadSteamApi(staging: File) {
        val archive = File(staging, "steamworks-release.zip")
        val target = File(staging, "steam_api64.dll")
        download("https://codeload.github.com/rlabrecque/Steamworks.NET/zip/refs/tags/2024.8.0",
            archive, "681a85c0701cd86fb8a95d74988bfb6c25c166f6c296ebdfd338ca1816b0963b")
        ZipFile(archive).use { zip ->
            val entry = checkNotNull(zip.getEntry("Steamworks.NET-2024.8.0/com.rlabrecque.steamworks.net/Plugins/steam_api64.dll"))
            zip.getInputStream(entry).use { input -> Files.copy(input, target.toPath()) }
        }
        check(matches(target, STEAM_HASH)) { "Steamworks x64 library failed verification." }
        Files.delete(archive.toPath())
    }

    private fun download(url: String, archive: File, expectedHash: String? = null) {
        try {
            val connection = URI(url).toURL().openConnection().apply {
                connectTimeout = 15000
                readTimeout = 60000
            }
            connection.getInputStream().use { input ->
                archive.outputStream().use { output -> input.copyTo(output) }
            }
            check(expectedHash == null || matches(archive, expectedHash)) { "SHA-256 mismatch." }
        } catch (error: Exception) {
            throw IllegalStateException("Could not download ${archive.name} from $url: ${error.message}", error)
        }
    }

    private fun unpackTools(tools: File) {
        unpackResource("windows-x64-tools.zip", tools)
        downloadNugetLibraries(tools, "patcher", "PatchTerraria")
        File(tools, "SdlWindowCompat.dll").copyTo(File(tools.parentFile, "SdlWindowCompat.dll"))
    }

    private fun unpackRuntime(tools: File) {
        val loader = File(tools, "loader")
        unpackResource("tefloader.zip", loader, "net10.0-windows/")
        unpackResource("tefkernel.zip", loader, only = KERNEL_NAME)
        check(File(loader, KERNEL_NAME).isFile && File(loader, LOADER_NAME).isFile) {
            "Missing bundled Windows x64 TEFLoader or TEFKernel."
        }
        downloadNugetLibraries(tools, "loader", "tefloader")
        Files.delete(File(loader, "nuget-dlls.sha256").toPath())
    }

    private fun unpackResource(resource: String, output: File, prefix: String = "", only: String? = null) {
        val bundle = checkNotNull(javaClass.getResourceAsStream("/$resource")) { "Missing $resource." }
        ZipInputStream(bundle).use { zip ->
            val root = output.toPath().toAbsolutePath().normalize()
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.name.startsWith(prefix) || (only != null && entry.name != only)) continue
                val target = root.resolve(entry.name.removePrefix(prefix)).normalize()
                check(target.startsWith(root)) { "Invalid x64 tool path: ${entry.name}" }
                if (entry.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(zip, target)
                }
            }
        }
    }

    private fun downloadNugetLibraries(tools: File, directory: String, name: String) {
        val packages = File(tools, "packages").apply { mkdir() }
        val output = File(tools, directory)
        val hashes = File(output, "nuget-dlls.sha256").readLines().associate {
            it.substringAfter(' ') to it.substringBefore(' ')
        }
        val deps = Json.parseToJsonElement(File(output, "$name.deps.json").readText()).jsonObject
        val runtime = deps.getValue("runtimeTarget").jsonObject.getValue("name").jsonPrimitive.content
        val targets = deps.getValue("targets").jsonObject.getValue(runtime).jsonObject
        val libraries = deps.getValue("libraries").jsonObject
        for ((key, description) in targets) {
            val library = libraries.getValue(key).jsonObject
            if (library.getValue("type").jsonPrimitive.contentOrNull != "package") continue
            val files = description.jsonObject["runtime"]?.jsonObject?.keys.orEmpty() +
                description.jsonObject["native"]?.jsonObject?.keys.orEmpty()
            if (files.isEmpty()) continue
            val packageName = key.substringBefore('/').lowercase()
            val version = key.substringAfter('/').lowercase()
            val archive = File(packages, "$packageName.$version.nupkg")
            if (!archive.exists()) {
                val url = "https://api.nuget.org/v3-flatcontainer/$packageName/$version/${archive.name}"
                download(url, archive)
            }
            ZipFile(archive).use { zip ->
                for (entry in files) {
                    val member = checkNotNull(zip.getEntry(entry)) { "Missing $entry in $key." }
                    val target = File(output, entry.substringAfterLast('/'))
                    zip.getInputStream(member).use { input -> Files.copy(input, target.toPath()) }
                    val hash = hashes[target.name]
                    check(hash != null && matches(target, hash)) { "SHA-256 mismatch for $key/$entry." }
                }
            }
        }
    }

    private fun runPatcher(staging: File, tools: File) {
        val patcher = File(tools, "patcher/PatchTerraria.exe")
        check(patcher.isFile) { "The manager is missing PatchTerraria.exe." }
        val log = File(tools, "patch.log")
        val process = ProcessBuilder(
            patcher.absolutePath, staging.absolutePath
        ).directory(staging).redirectErrorStream(true).redirectOutput(log).start()
        process.outputStream.close()
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            process.waitFor()
            error("The Terraria x64 patch timed out.")
        }
        check(process.exitValue() == 0) { "Terraria x64 patch failed: ${log.readText().takeLast(1800)}" }
    }

    private fun matches(file: File, expected: String): Boolean {
        return file.isFile && sha256(file).equals(expected, ignoreCase = true)
    }

    private fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val length = input.read(buffer)
                if (length < 0) break
                hash.update(buffer, 0, length)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
}
