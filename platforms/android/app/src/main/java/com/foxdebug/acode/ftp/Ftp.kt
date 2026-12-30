package com.foxdebug.acode.ftp

import android.app.Activity
import android.content.Context
import android.util.Log
import com.foxdebug.acode.runtime.BridgeContext
import com.foxdebug.acode.runtime.Callback
import com.foxdebug.acode.runtime.RuntimeBaseApplication
import com.foxdebug.acode.runtime.Service
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPConnectionClosedException
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.json.JSONArray
import org.json.JSONObject

class Ftp : Service() {
    companion object {
        private const val TAG = "FTP"
        private const val LOGIN_TIMEOUT_MS = 60_000
        private val DATA_TIMEOUT: Duration = Duration.ofSeconds(30)

        private tailrec fun getBaseName(path: String): String {
            val lastSepIndex = path.lastIndexOf('/')
            if (lastSepIndex >= 0 && lastSepIndex == path.length - 1) {
                return getBaseName(path.substring(0, lastSepIndex))
            }
            return path.substring(lastSepIndex + 1)
        }

        private fun getParentPath(path: String): String {
            var lastSepIndex = path.lastIndexOf('/')
            if (lastSepIndex > 0 && lastSepIndex == path.length - 1) {
                lastSepIndex = path.substring(0, lastSepIndex).lastIndexOf('/')
            }
            return if (lastSepIndex >= 0) path.substring(0, lastSepIndex) else ""
        }

        /** FTPClient.listFiles returns no files, not an error, when a transfer fails. */
        @Throws(IOException::class)
        private fun listFiles(client: FTPClient, path: String): Array<FTPFile> {
            val files = DataConnection.transfer(client) { client.listFiles(path) }
            val reply = client.replyCode
            if (
                !FTPReply.isPositiveCompletion(reply) &&
                reply != FTPReply.FILE_ACTION_NOT_TAKEN &&
                reply != FTPReply.FILE_UNAVAILABLE
            ) {
                throw IOException(client.replyString.trim())
            }
            return files ?: emptyArray()
        }
    }

    internal val ftpProfiles = ConcurrentHashMap<String, FTPClient>()
    private val connectionLocks = ConcurrentHashMap<String, Any>()
    internal var context: Context? = null
    internal var activity: Activity? = null
    internal var connectionID: String? = null

    override fun initialize(bridgeContext: BridgeContext) {
        super.initialize(bridgeContext)
        context = bridgeContext.webActivity
        activity = bridgeContext.webActivity
    }

    override fun execute(
        action: String,
        args: JSONArray,
        callback: Callback
    ): Boolean {
        return try {
            when (action) {
                "connect" -> connect(args, callback)
                "listDirectory" -> listDirectory(args, callback)
                "exists" -> exists(args, callback)
                "sendNoOp" -> sendNoOp(args, callback)
                "deleteFile" -> deleteFile(args, callback)
                "deleteDirectory" -> deleteDirectory(args, callback)
                "rename" -> rename(args, callback)
                "downloadFile" -> downloadFile(args, callback)
                "uploadFile" -> uploadFile(args, callback)
                "getKeepAlive" -> getKeepAlive(args, callback)
                "execCommand" -> execCommand(args, callback)
                "isConnected" -> isConnected(args, callback)
                "disconnect" -> disconnect(args, callback)
                "createDirectory" -> createDirectory(args, callback)
                "changeDirectory" -> changeDirectory(args, callback)
                "changeToParentDirectory" -> changeToParentDirectory(args, callback)
                "getWorkingDirectory" -> getWorkingDirectory(args, callback)
                "getStat" -> getStat(args, callback)
                else -> {
                    callback.error("Unknown action: $action")
                    return false
                }
            }
            true
        } catch (e: Exception) {
            callback.error(errMessage(e))
            false
        }
    }

    @JvmOverloads
    fun connect(args: JSONArray, callback: Callback, isRetry: Boolean = false) {
        val host = args.optString(0)
        val port = args.optInt(1)
        val username = args.optString(2)
        val password = args.optString(3)
        val active = "active" == args.optString(4)
        val secure = "ftps" == args.optString(5)
        val ftpId = getFtpId(host, port, username, active, secure)

        connectionQueue(ftpId).execute {
            var ftp: FTPClient? = null
            try {
                ftp = ftpProfiles[ftpId]
                if (ftp != null) {
                    val reply = ftp.replyCode
                    if (
                        secure == (ftp is FTPSClient) &&
                        ftp.isConnected &&
                        FTPReply.isPositiveCompletion(reply)
                    ) {
                        ftp.sendNoOp()
                        Log.d(TAG, "FTPClient ($ftpId) is connected")
                        callback.success(ftpId)
                        return@execute
                    }
                    Log.d(TAG, "FTPClient ($ftpId) is not connected")
                    ftp.disconnect()
                    ftpProfiles.remove(ftpId, ftp)
                    Log.d(TAG, "FTPClient ($ftpId) disconnecting...")
                }

                ftp = if (secure) {
                    ProtectedFtpClient(SSLContext.getDefault())
                } else {
                    PlainFtpClient()
                }
                ftp.controlEncoding = StandardCharsets.UTF_8.name()
                ftp.setDataTimeout(DATA_TIMEOUT)
                Log.d(TAG, "FTPClient ($ftpId) connecting...")
                ftp.connect(host, port)
                ftp.soTimeout = LOGIN_TIMEOUT_MS
                ftp.controlKeepAliveTimeout = Duration.ofSeconds(300)

                if (active) {
                    Log.d(TAG, "Entering Local Active mode")
                    ftp.enterLocalActiveMode()
                } else {
                    Log.d(TAG, "Entering Passive Active mode")
                    ftp.enterLocalPassiveMode()
                }

                Log.d(TAG, "FTPClient ($ftpId) logging in...")
                ftp.login(username, password)

                val reply = ftp.replyCode
                if (!FTPReply.isPositiveCompletion(reply)) {
                    ftp.disconnect()
                    Log.d(TAG, "FTPClient ($ftpId) server refused connection.")
                    callback.error("FTP server refused connection.")
                    return@execute
                }

                if (ftp is ProtectedFtpClient) {
                    ftp.protectDataConnections()
                }

                ftp.soTimeout = 0
                ftp.listHiddenFiles = true
                ftpProfiles[ftpId] = ftp
                Log.d(TAG, "FTPClient ($ftpId) connected")
                callback.success(ftpId)
            } catch (e: Exception) {
                Log.e(TAG, "FTPClient ($ftpId)", e)
                if (ftp != null) {
                    ftpProfiles.remove(ftpId, ftp)
                    try {
                        ftp.disconnect()
                    } catch (disconnectError: IOException) {
                        Log.e(TAG, "FTPClient ($ftpId)", disconnectError)
                    }
                }

                if (!isRetry) {
                    connect(args, callback, true)
                    return@execute
                }
                callback.error(errMessage(e))
            }
        }
    }
    fun listDirectory(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                val path = args.optString(1).takeIf { !it.isNullOrEmpty() } ?: "/"
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                val files = listFiles(ftp, path)
                Log.d(TAG, "FTPClient ($ftpId) Listing files in $path")
                Log.d(TAG, "FTPClient ($ftpId) Found ${files.size} files.")

                val jsonFiles = JSONArray()
                for (file in files) {
                    val filename = file.name ?: continue
                    if (filename == "." || filename == "..") continue

                    val jsonFile = JSONObject().apply {
                        put("name", filename)
                        put("length", file.size)
                        put("url", joinPath(path, filename))

                        if (file.isSymbolicLink) {
                            put("isLink", true)
                            val linkTarget = file.link
                            put("link", linkTarget)
                            if (!linkTarget.isNullOrEmpty()) {
                                val linkPath = if (linkTarget.startsWith("/")) {
                                    linkTarget
                                } else {
                                    joinPath(path, linkTarget)
                                }
                                try {
                                    val targetFiles = listFiles(ftp, linkPath)
                                    if (targetFiles.isNotEmpty()) {
                                        val targetFile = targetFiles[0]
                                        put("isFile", targetFile.isFile)
                                        put("isDirectory", targetFile.isDirectory)
                                        put("url", linkPath)
                                    } else {
                                        put("isFile", false)
                                        put("isDirectory", false)
                                    }
                                } catch (_: Exception) {
                                    put("isFile", false)
                                    put("isDirectory", false)
                                }
                            } else {
                                put("isFile", false)
                                put("isDirectory", false)
                            }
                        } else {
                            put("isLink", false)
                            put("isDirectory", file.isDirectory)
                            put("isFile", file.isFile)
                            put("link", JSONObject.NULL)
                        }

                        put("lastModified", file.timestamp?.timeInMillis ?: 0L)
                        put("canWrite", file.hasPermission(FTPFile.USER_ACCESS, FTPFile.WRITE_PERMISSION))
                        put("canRead", file.hasPermission(FTPFile.USER_ACCESS, FTPFile.READ_PERMISSION))
                    }
                    jsonFiles.put(jsonFile)
                }
                callback.success(jsonFiles)
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun exists(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val rawPath = args.optString(1)
        connectionQueue(ftpId).execute {
            val path = rawPath.takeIf { !it.isNullOrEmpty() } ?: "/"
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                val ftpFiles = listFiles(ftp, path)
                callback.success(if (ftpFiles.isNotEmpty()) 1 else 0)
            } catch (e: Exception) {
                Log.e(TAG, "FTPClient ($ftpId) path: $path", e)
                callback.error(errMessage(e))
            }
        }
    }

    fun sendNoOp(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        connectionQueue(ftpId).execute {
            try {
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }
                ftp.sendNoOp()
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun deleteFile(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val path = args.optString(1)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (path.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.deleteFile(path)
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun deleteDirectory(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val path = args.optString(1)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (path.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                Log.d(TAG, "Deleting directory $path")
                emptyDirectory(path, ftp)
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }
    fun rename(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val oldPath = args.optString(1)
        val newPath = args.optString(2)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (oldPath.isNullOrEmpty()) {
                    callback.error("Old path is required.")
                    return@execute
                }
                if (newPath.isNullOrEmpty()) {
                    callback.error("New path is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                val parentPath = getParentPath(oldPath)
                val ftpFiles = listFiles(ftp, parentPath)

                Log.d(TAG, "Renaming $oldPath to $newPath")
                ftp.rename(oldPath, newPath)

                val newFile = listFiles(ftp, newPath)
                if (newFile.isNotEmpty()) {
                    callback.success(newPath)
                } else {
                    val latestFtpFiles = listFiles(ftp, parentPath)
                    val changedFile = latestFtpFiles.firstOrNull { latest ->
                        ftpFiles.none { old -> old.name == latest.name }
                    }

                    if (changedFile != null) {
                        val changedFilePath = joinPath(parentPath, changedFile.name)
                        ftp.rename(changedFilePath, oldPath)
                    }
                    callback.error("Failed to rename file")
                }
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun downloadFile(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val path = args.optString(1)
        val localFilePath = args.optString(2)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (path.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                if (localFilePath.isNullOrEmpty()) {
                    callback.error("Local file is required.")
                    return@execute
                }

                val localFile = File(URI(localFilePath))
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.setFileType(FTP.BINARY_FILE_TYPE)
                if (localFile.exists()) {
                    localFile.delete()
                }

                val found = DataConnection.transfer(ftp) {
                    val inputStream = ftp.retrieveFileStream(path) ?: return@transfer false
                    inputStream.use { input ->
                        FileOutputStream(localFile).use { output ->
                            input.copyTo(output, bufferSize = 1024)
                        }
                    }
                    true
                }

                if (!found) {
                    Log.d(TAG, "FTPClient ($ftpId) path: $path - not found")
                    callback.error("File not found.")
                    return@execute
                }

                if (!ftp.completePendingCommand()) {
                    ftp.logout()
                    ftp.disconnect()
                    callback.error("File transfer failed.")
                    return@execute
                }

                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun uploadFile(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val localFilePath = args.optString(1)
        val remoteFilePath = args.optString(2)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (remoteFilePath.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                if (localFilePath.isNullOrEmpty()) {
                    callback.error("Local file is required.")
                    return@execute
                }

                Log.d("FTPUpload", "uploadFile: $localFilePath")
                val localFile = File(URI(localFilePath))
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.setFileType(FTP.BINARY_FILE_TYPE)
                Log.d("FTPUpload", "Destination $remoteFilePath")

                val accepted = DataConnection.transfer(ftp) {
                    FileInputStream(localFile).use { input ->
                        val outputStream = ftp.storeFileStream(remoteFilePath) ?: return@transfer false
                        outputStream.use { output ->
                            input.copyTo(output, bufferSize = 1024)
                        }
                    }
                    true
                }

                if (!accepted) {
                    callback.error("File not found.")
                    return@execute
                }

                if (!ftp.completePendingCommand()) {
                    ftp.logout()
                    ftp.disconnect()
                    callback.error("File transfer failed.")
                    return@execute
                }

                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun getKeepAlive(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                callback.success(ftp.controlKeepAliveTimeout.seconds.toInt())
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun execCommand(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val command = args.optString(1)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (command.isNullOrEmpty()) {
                    callback.error("Command is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.sendCommand(command)
                callback.success(ftp.replyString)
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }
    fun isConnected(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        RuntimeBaseApplication.threadPool.execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                callback.success(if (ftp.isConnected) 1 else 0)
            } catch (e: Exception) {
                Log.e(TAG, "FTPClient", e)
                callback.error(errMessage(e))
            }
        }
    }

    fun disconnect(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        RuntimeBaseApplication.threadPool.execute {
            try {
                val ftp = ftpProfiles[ftpId]
                if (ftp != null) {
                    ftp.disconnect()
                    ftpProfiles.remove(ftpId)
                }
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun createDirectory(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val path = args.optString(1)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (path.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.makeDirectory(path)
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun changeDirectory(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val path = args.optString(1)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (path.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.changeWorkingDirectory(path)
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun changeToParentDirectory(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                ftp.changeToParentDirectory()
                callback.success()
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun getWorkingDirectory(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                callback.success(ftp.printWorkingDirectory())
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    fun getStat(args: JSONArray, callback: Callback) {
        val ftpId = args.optString(0)
        val path = args.optString(1)
        connectionQueue(ftpId).execute {
            try {
                if (ftpId.isNullOrEmpty()) {
                    callback.error("FTP ID is required.")
                    return@execute
                }
                if (path.isNullOrEmpty()) {
                    callback.error("Path is required.")
                    return@execute
                }
                val ftp = ftpProfiles[ftpId] ?: run {
                    callback.error("FTP client not found.")
                    return@execute
                }

                val files = listFiles(ftp, path)
                if (files.isEmpty()) {
                    callback.error("File not found.")
                    return@execute
                }

                val file = files[0]
                val stat = JSONObject().apply {
                    put("isFile", file.isFile)
                    put("isValid", file.isValid)
                    put("isUnknown", file.isUnknown)
                    put("isDirectory", file.isDirectory)
                    put("isLink", file.isSymbolicLink)
                    put("linkCount", file.hardLinkCount)
                    put("length", file.size)
                    put("name", getBaseName(file.name ?: ""))
                    put("lastModified", file.timestamp?.timeInMillis ?: 0L)
                    put("link", file.link)
                    put("group", file.group)
                    put("user", file.user)
                    put("canWrite", file.hasPermission(FTPFile.USER_ACCESS, FTPFile.WRITE_PERMISSION))
                    put("canRead", file.hasPermission(FTPFile.USER_ACCESS, FTPFile.READ_PERMISSION))
                }
                callback.success(stat)
            } catch (e: Exception) {
                callback.error(errMessage(e))
            }
        }
    }

    /** Runs one task at a time per connection, as FTPClient is not thread safe. */
    private fun connectionQueue(ftpId: String): Executor {
        val lock = connectionLocks.computeIfAbsent(ftpId) { Any() }
        return Executor { task ->
            RuntimeBaseApplication.threadPool.execute {
                synchronized(lock) {
                    task.run()
                }
            }
        }
    }

    private fun getFtpId(
        host: String,
        port: Int,
        username: String,
        active: Boolean,
        secure: Boolean
    ): String =
        JSONArray()
            .put(if (secure) "ftps" else "ftp")
            .put(username)
            .put(host)
            .put(port)
            .put(active)
            .toString()

    private fun errMessage(e: Exception): String =
        e.message?.takeIf { it.isNotEmpty() } ?: e.toString()

    @Throws(FTPConnectionClosedException::class, IOException::class)
    private fun emptyDirectory(directory: String, client: FTPClient) {
        val files = listFiles(client, directory)
        for (file in files) {
            val filename = file.name ?: continue
            if (filename == "." || filename == "..") continue
            val childPath = "$directory/$filename"
            if (file.isDirectory) {
                Log.d(TAG, "Removing directory: $filename")
                emptyDirectory(childPath, client)
            } else {
                Log.d(TAG, "Removing file: $filename")
                client.deleteFile(childPath)
            }
        }
        client.removeDirectory(directory)
    }

    private fun joinPath(p1: String, p2: String): String {
        val base = if (p1.endsWith("/")) p1 else "$p1/"
        return base + p2
    }
}
