package com.videodl.app

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

/**
 * 不跟随链接的文件操作（视频任务的工作区、种子缓存用，见 [VideoJobs]、importTorrent）。
 * 安卓 8 起和以前一样用 java.nio.file；安卓 7 没有 java.nio.file（也没有 File.toPath），
 * 用 lstat / rename / remove 做同样的事：是链接就只看、只删链接本身，不进它指向的地方。
 */
internal object Fs {
    /** 能用 java.nio.file。单元测试在电脑的 Java 里跑，SDK_INT 是 0，那里也有 */
    @ChecksSdkIntAtLeast(api = 26)
    val nio = Build.VERSION.SDK_INT >= 26 || Build.VERSION.SDK_INT == 0

    /** Files.readAttributes 里用到的几样。modified：修改时间（纳秒） */
    class Attrs(val isDirectory: Boolean, val isRegularFile: Boolean, val size: Long, val modified: Long,
                val fileKey: Any?, val creation: String)

    private fun lstat(f: File): StructStat? = try {
        Os.lstat(f.path)
    } catch (_: ErrnoException) {
        null
    }

    private fun io(e: ErrnoException) = IOException(e.message, e)

    fun isDirectory(f: File): Boolean =
        if (nio) Files.isDirectory(f.toPath(), NOFOLLOW_LINKS) else lstat(f)?.let { OsConstants.S_ISDIR(it.st_mode) } == true

    fun isRegularFile(f: File): Boolean =
        if (nio) Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS) else lstat(f)?.let { OsConstants.S_ISREG(it.st_mode) } == true

    /** 有这一项（是链接也算，不管指向的在不在） */
    fun exists(f: File): Boolean = if (nio) Files.exists(f.toPath(), NOFOLLOW_LINKS) else lstat(f) != null

    /** 不跟随链接读属性；读不到抛 IOException（和 Files.readAttributes 一样） */
    fun attributes(f: File): Attrs {
        if (nio) return nioAttributes(f)
        val s = try {
            Os.lstat(f.path)
        } catch (e: ErrnoException) {
            throw io(e)
        }
        // 到这里一定是安卓 7（8.1 才有纳秒的 st_mtim），修改时间只到秒。fileKey 和安卓自带的 java.nio 写法一样
        val modified = s.st_mtime * 1_000_000_000L
        return Attrs(OsConstants.S_ISDIR(s.st_mode), OsConstants.S_ISREG(s.st_mode), s.st_size, modified,
            "(dev=${java.lang.Long.toHexString(s.st_dev)},ino=${s.st_ino})", modified.toString())
    }

    @RequiresApi(26)
    private fun nioAttributes(f: File): Attrs {
        val a = Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return Attrs(a.isDirectory, a.isRegularFile, a.size(), a.lastModifiedTime().to(TimeUnit.NANOSECONDS),
            a.fileKey(), a.creationTime().toString())
    }

    /** 同一个文件夹里改名，原子地换掉 [dest]（有就覆盖） */
    fun replace(src: File, dest: File) {
        if (nio) {
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        }
        try {
            Os.rename(src.path, dest.path)
        } catch (e: ErrnoException) {
            throw io(e)
        }
    }

    /** 删一个文件、链接或空文件夹；删不掉抛 IOException */
    fun delete(f: File) {
        if (nio) {
            Files.delete(f.toPath())
            return
        }
        try {
            Os.remove(f.path)           // 文件夹走 rmdir，链接只删链接
        } catch (e: ErrnoException) {
            throw io(e)
        }
    }

    /** 本来就没有返回 false；删不掉抛 IOException */
    fun deleteIfExists(f: File): Boolean {
        if (nio) return Files.deleteIfExists(f.toPath())
        return try {
            Os.remove(f.path)
            true
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) false else throw io(e)
        }
    }

    /** [top] 和它下面的每一项（先父后子），不进链接指向的文件夹。[top] 不在时抛 IOException */
    fun <T> walk(top: File, block: (Sequence<File>) -> T): T {
        if (nio) return nioWalk(top, block)
        if (lstat(top) == null) throw IOException("没有 $top")
        return block(legacyWalk(top))
    }

    @RequiresApi(26)
    private fun <T> nioWalk(top: File, block: (Sequence<File>) -> T): T =
        Files.walk(top.toPath()).use { paths -> block(paths.iterator().asSequence().map { it.toFile() }) }

    private fun legacyWalk(f: File): Sequence<File> = sequence {
        yield(f)
        if (lstat(f)?.let { OsConstants.S_ISDIR(it.st_mode) } != true) return@sequence
        for (name in f.list().orEmpty()) yieldAll(legacyWalk(File(f, name)))
    }

    /** 删掉文件夹里的全部内容（[top] 自己和 [keep] 留着），不跟随链接。个别删不掉时接着删其余的 */
    fun emptyTree(top: File, keep: File? = null) {
        runCatching {
            if (nio) nioEmpty(top.toPath(), keep?.toPath())
            else if (isDirectory(top)) legacyEmpty(top, keep)
        }
    }

    @RequiresApi(26)
    private fun nioEmpty(root: Path, kept: Path?) {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file != kept) runCatching { Files.delete(file) }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (dir != root) runCatching { Files.delete(dir) }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun legacyEmpty(dir: File, keep: File?) {
        for (name in dir.list().orEmpty()) {
            val f = File(dir, name)
            if (f == keep) continue
            val s = lstat(f) ?: continue
            if (OsConstants.S_ISDIR(s.st_mode)) legacyEmpty(f, keep)
            runCatching { Os.remove(f.path) }
        }
    }

    /** 新建文件来写；已经有了（是链接也算）就抛 IOException，和 StandardOpenOption.CREATE_NEW 一样 */
    fun createNew(f: File): OutputStream {
        if (nio) return Files.newOutputStream(f.toPath(), StandardOpenOption.CREATE_NEW)
        val fd = try {
            Os.open(f.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL, 0x1b6)    // 0666，再按 umask
        } catch (e: ErrnoException) {
            throw io(e)
        }
        // 用文件描述符建的 FileOutputStream 关掉时不一定关描述符，自己关
        return object : FilterOutputStream(FileOutputStream(fd)) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)      // 默认是一个字节一个字节写
            override fun close() {
                try {
                    super.close()
                } finally {
                    runCatching { Os.close(fd) }
                }
            }
        }
    }

    /** 不跟随链接读出整个文件（只用来读小文件） */
    fun readBytes(f: File): ByteArray {
        if (nio) return Files.newInputStream(f.toPath(), NOFOLLOW_LINKS).use { it.readBytes() }
        val fd = try {
            Os.open(f.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        } catch (e: ErrnoException) {
            throw io(e)
        }
        try {
            return FileInputStream(fd).readBytes()
        } finally {
            runCatching { Os.close(fd) }
        }
    }
}
