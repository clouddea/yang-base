package com.cloudea.yangbase.storage

import com.cloudea.yangbase.common.Epoch
import com.cloudea.yangbase.common.ShardId
import com.cloudea.yangbase.common.metrics.Metrics
import com.cloudea.yangbase.objectstore.ObjectKeys
import com.cloudea.yangbase.objectstore.ObjectStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * `commit_mode=local` 的本地磁盘 WAL 暂存区（write-behind spool）。
 *
 * ## 它解决什么
 *
 * SYNC/BATCH 下每一批提交都要等一次对象存储 PUT（区域内 10–60ms，尾部上百毫秒）。
 * 组提交只能摊薄**请求数**，摊不掉**每批的往返延迟**——小事务的 p99 因此被网络 RTT 钉死。
 *
 * 本地模式把提交路径改成：**追加到本地磁盘 → fsync → ACK**，PUT 由后台协程顺序补上。
 * 提交延迟从「窗口 + RTT」降到「窗口 + 一次本地 fsync」。
 *
 * ## 语义边界（必须如实文档化）
 *
 * - **进程崩溃 RPO = 0**：ACK 之前已经 fsync，重启后 [recover] 会把未上传的批补传，
 *   再走正常的 WAL 重放。这是它和 `async` 的关键差别。
 * - **节点/磁盘丢失 RPO > 0**：还没上传的批只在这块盘上。CN 被销毁、盘被格式化，
 *   这部分已 ACK 的写入就没了。上限是「未上传批数 × 批大小」。
 * - **跨 CN 可见性晚一个 RTT**：和 `async` 一样，别的 CN 要等对象落盘才看得到。
 *
 * ## 文件布局
 *
 * ```
 * <root>/{tableId}/{partitionId}/e{epoch}/{seq}.wal
 * ```
 *
 * 一批一个文件，先写 `{seq}.wal.tmp` 再原子改名。这样**上传协程永远看不到写了一半的文件**：
 * 目录里出现的名字就是完整内容。崩溃留下的 `.tmp` 在打开时清理。
 */
class LocalWalSpool private constructor(
    val dir: Path,
    val epoch: Long,
) {
    /**
     * 写一批。返回时内容已经在磁盘上（fsync 过），但**还没有**上传对象存储。
     *
     * 调用方（[WalWriter] 的组提交循环）是单协程，不需要内部加锁。
     */
    fun append(seq: Long, bytes: ByteArray) {
        Files.createDirectories(dir)
        val tmp = dir.resolve("$seq.wal.tmp")
        val dst = dir.resolve("$seq.wal")
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        ).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) ch.write(buf)
            // force(true)：内容 + 元数据。少这一点，「重启后文件在、内容是空的」就会真的发生。
            ch.force(true)
        }
        Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        fsyncDir()
    }

    /** 尚未上传成功、但已经 ACK 的批序号，升序。 */
    fun pendingSeqs(): List<Long> {
        if (!Files.isDirectory(dir)) return emptyList()
        val out = ArrayList<Long>()
        Files.newDirectoryStream(dir).use { ds ->
            for (p in ds) {
                val n = p.fileName.toString()
                if (n.endsWith(".wal")) n.removeSuffix(".wal").toLongOrNull()?.let { out.add(it) }
            }
        }
        out.sort()
        return out
    }

    fun maxPendingSeq(): Long = pendingSeqs().lastOrNull() ?: -1L

    fun read(seq: Long): ByteArray = Files.readAllBytes(dir.resolve("$seq.wal"))

    fun delete(seq: Long) {
        runCatching { Files.deleteIfExists(dir.resolve("$seq.wal")) }
    }

    fun clear() {
        if (!Files.isDirectory(dir)) return
        Files.newDirectoryStream(dir).use { ds -> for (p in ds) runCatching { Files.deleteIfExists(p) } }
        runCatching { Files.deleteIfExists(dir) }
    }

    /**
     * 启动恢复：把上次进程留下的每一批按序号补传到对象存储。
     *
     * **必须在 WAL 重放之前调用**，否则这些已经 ACK 的写入对重放不可见。
     * 上传失败直接抛出——此时继续启动会以「数据已丢」的假象对外服务，
     * 比启动失败坏得多。
     */
    suspend fun recover(store: ObjectStore, shard: ShardId) {
        val seqs = pendingSeqs()
        if (seqs.isEmpty()) return
        val e = Epoch(epoch)
        for (seq in seqs) {
            val bytes = read(seq)
            var attempt = 0
            while (true) {
                try {
                    store.put(ObjectKeys.walBatch(shard, e, seq), bytes)
                    delete(seq)
                    Metrics.onLocalWalRecovered()
                    break
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    attempt++
                    if (attempt >= 5) {
                        throw IllegalStateException(
                            "本地 WAL 恢复失败：无法上传 $seq（$dir）；拒绝以可能丢数据的状态启动",
                            t,
                        )
                    }
                    delay(minOf(2_000L, 50L shl minOf(attempt - 1, 5)))
                }
            }
        }
        runCatching { Files.deleteIfExists(dir) }
    }

    private fun fsyncDir() {
        // 目录项也要落盘，否则「文件已经改名」这件事在掉电后可能不存在。
        // 有些文件系统（部分网络盘、容器卷）不允许对目录 force，失败不致命：
        // 此时回退到「文件内容有 fsync、目录项由文件系统自行保证」。
        runCatching {
            FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
        }
    }

    companion object {
        /** 打开（或创建）某个分片在某个 epoch 下的暂存目录。 */
        fun forShard(root: Path, shard: ShardId, epoch: Long): LocalWalSpool {
            val dir = root.resolve(shard.table.value.toString())
                .resolve(shard.partition.value.toString())
                .resolve("e$epoch")
            return LocalWalSpool(dir, epoch)
        }

        /** 现有的 epoch 目录，升序。用来在启动时判断「本地还有哪个 epoch 的尾巴」。 */
        fun existingEpochs(root: Path, shard: ShardId): List<Long> {
            val shardDir = root.resolve(shard.table.value.toString())
                .resolve(shard.partition.value.toString())
            if (!Files.isDirectory(shardDir)) return emptyList()
            val out = ArrayList<Long>()
            Files.newDirectoryStream(shardDir).use { ds ->
                for (p in ds) {
                    val n = p.fileName.toString()
                    if (n.startsWith("e")) n.removePrefix("e").toLongOrNull()?.let { out.add(it) }
                }
            }
            out.sort()
            return out
        }

        /** 清掉某个分片所有 epoch 的本地暂存（发布/测试收尾用，不在热路径上）。 */
        fun clearShard(root: Path, shard: ShardId) {
            for (e in existingEpochs(root, shard)) forShard(root, shard, e).clear()
        }
    }
}
