package dev.brewkits.kmpworkmanager.sample.utils

import java.io.File

actual fun createDummyFiles(context: Any): Pair<String, String> {
    val directory = (context as? DesktopContext)?.workingDirectory ?: desktopWorkingDirectory()

    val uploadFile = File(directory, "upload_test.txt")
    if (!uploadFile.exists()) {
        uploadFile.writeText("This is a dummy file for upload demo.")
    }

    val compressFolder = File(directory, "compress_me")
    if (!compressFolder.exists()) {
        compressFolder.mkdirs()
        File(compressFolder, "file1.txt").writeText("Content of file 1")
        File(compressFolder, "file2.txt").writeText("Content of file 2")
    }
    return Pair(uploadFile.absolutePath, compressFolder.absolutePath)
}

actual fun getDummyDownloadPath(context: Any): String {
    val directory = (context as? DesktopContext)?.workingDirectory ?: desktopWorkingDirectory()
    return File(directory, "download_test.bin").absolutePath
}

actual fun getDummyUploadPath(context: Any): String {
    val directory = (context as? DesktopContext)?.workingDirectory ?: desktopWorkingDirectory()
    return File(directory, "upload_test.txt").absolutePath
}

actual fun getDummyCompressionInputPath(context: Any): String {
    val directory = (context as? DesktopContext)?.workingDirectory ?: desktopWorkingDirectory()
    return File(directory, "compress_me").absolutePath
}

actual fun getDummyCompressionOutputPath(context: Any): String {
    val directory = (context as? DesktopContext)?.workingDirectory ?: desktopWorkingDirectory()
    return File(directory, "compressed.zip").absolutePath
}

