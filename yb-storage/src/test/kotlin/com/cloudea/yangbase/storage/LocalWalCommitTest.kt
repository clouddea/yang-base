package com.cloudea.yangbase.storage

import com.cloudea.yangbase.common.ColumnDef
import com.cloudea.yangbase.common.ColumnType
import com.cloudea.yangbase.common.Datum
import com.cloudea.yangbase.common.KeyEncoder
import com.cloudea.yangbase.common.PartitionId
import com.cloudea.yangbase.common.ReadTs
import com.cloudea.yangbase.common.RowCodec
import com.cloudea.yangbase.common.ShardId
import com.cloudea.yangbase.common.TableId
import com.cloudea.yangbase.common.TableSchema
import com.cloudea.yangbase.objectstore.ByteRange
import com.cloudea.yangbase.objectstore.ETag
import com.cloudea.yangbase.objectstore.ListPage
import com.cloudea.yangbase.objectstore.MemoryObjectStore
import com.cloudea.yangbase.objectstore.ObjectKeys
import com.cloudea.yangbase.objectstore.ObjectMeta
import com.cloudea.yangbase.objectstore.ObjectStore
import com.cloudea.yangbase.objectstore.ObjectStoreCapabilities
import com.cloudea.yangbase.objectstore.Precondition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `commit_mode=local`（本地磁盘 WAL + 后台上传）的语义边界。
 *
 * 这里断言的不是「更快」——那是基准的事——而是**承诺的边界**：
 *
 *  1. ACK 时对象存储上还没有（否则就是同步等待，白忙一场）；
 *  2. 但本地文件已经 fsync，所以**进程崩溃后重开**必须把数据找回来（RPO=0 for crash）；
 *  3. 上传成功后本地文件要删掉，否则盘会无限涨；
 *  4. 半写的 `.tmp` 不能被当成有效批次上传（否则会把损坏的 WAL 对象写进真相源）。
 */
class LocalWalCommitTest {

    private val shard = ShardId(TableId(3001), PartitionId(0))
    private val epoch = 1L

    private val schema = TableSchema(
        tableId = 3001,
        databaseId = 1,
        name = "t_local",
        version = 1,
        columns = listOf(
            ColumnDef("id", ColumnType.BIGINT, nullable = false),
            ColumnDef("name", ColumnType.VARCHAR, length = 64),
        ),
        primaryKey = listOf("id"),
    )

    private fun tmpRoot(): Path = Files.createTempDirectory("yb-local-wal-test")

    private fun keyOf(id: Long): ByteArray =
        KeyEncoder.encodeKey(listOf(Datum.I64(id)), schema, listOf(0))

    private fun rowOf(id: Long, name: String): ByteArray =
        RowCodec.encode(listOf(Datum.I64(id), Datum.Str(name)))

    @Test
    fun `暂存区：append 后待传列表可见，recover 上传并删除本地副本`() = runBlocking {
        val root = tmpRoot()
        val spool = LocalWalSpool.forShard(root, shard, epoch)
        spool.append(7, byteArrayOf(1, 2, 3))
        spool.append(8, byteArrayOf(4, 5, 6))
        assertEquals(listOf(7L, 8L), spool.pendingSeqs())

        val store = MemoryObjectStore()
        spool.recover(store, shard)

        assertTrue(store.exists(ObjectKeys.walBatch(shard, com.cloudea.yangbase.common.Epoch(epoch), 7)))
        assertTrue(store.exists(ObjectKeys.walBatch(shard, com.cloudea.yangbase.common.Epoch(epoch), 8)))
        assertEquals(emptyList(), spool.pendingSeqs(), "补传成功后本地副本必须删除，否则盘会无限涨")
    }

    @Test
    fun `暂存区：半写的 tmp 不算有效批次`() = runBlocking {
        val root = tmpRoot()
        val spool = LocalWalSpool.forShard(root, shard, epoch)
        Files.createDirectories(spool.dir)
        Files.write(spool.dir.resolve("9.wal.tmp"), byteArrayOf(0, 0, 0))
        assertEquals(emptyList(), spool.pendingSeqs(), "只认 .wal：写了一半的 .tmp 绝不能上传")
        assertEquals(-1L, spool.maxPendingSeq())
    }

    @Test
    fun `WalWriter：PUT 未完成时已 ACK，但本地文件已经在`() = runBlocking {
        val root = tmpRoot()
        val store = GatedStore(MemoryObjectStore())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val spool = LocalWalSpool.forShard(root, shard, epoch)
        val writer = WalWriter(
            store, shard, com.cloudea.yangbase.common.Epoch(epoch), startSeq = 1,
            mode = CommitMode.LOCAL, scope = scope, spool = spool,
        )
        val job = writer.start()

        val r = withTimeout(5_000) {
            writer.submit(WalBatch("tx-local", 100, listOf(WalOp("k".toByteArray(), "v".toByteArray()))))
        }
        assertFalse(r.durable, "对象存储还没落盘，durable 必须如实报 false")
        assertEquals(listOf(r.walSeq), spool.pendingSeqs(), "ACK 时本地副本必须已经在")

        store.release()
        withTimeout(5_000) {
            while (spool.pendingSeqs().isNotEmpty()) delay(10)
        }
        assertEquals(emptyList(), spool.pendingSeqs(), "后台上传成功后本地副本要删除")
        assertTrue(store.delegate.exists(ObjectKeys.walBatch(shard, com.cloudea.yangbase.common.Epoch(epoch), r.walSeq)))

        writer.close()
        job.cancel()
        scope.cancel()
    }

    @Test
    fun `LsmStore：进程崩溃后重开，本地 WAL 先补传再重放，数据不丢`() = runBlocking {
        val root = tmpRoot()
        val inner = MemoryObjectStore()

        // 第一段生命周期：对象存储卡住（模拟断网），写入在本地 ACK 后「进程崩溃」
        val gated = GatedStore(inner)
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val lsm1 = LsmStore(
            store = gated, shard = shard, schema = schema,
            cache = BlockCache(8L * 1024 * 1024), nodeId = "cn-1", scope = scope1,
            commitMode = CommitMode.LOCAL, localWalDir = root,
        )
        lsm1.open()
        lsm1.write(WalBatch("tx-1", 100, listOf(WalOp(keyOf(1), rowOf(1, "alice")))))
        // 不 close、不 flush：这就是 kill -9
        scope1.cancel()

        // 第二段生命周期：同一个本地盘 + 恢复后的对象存储
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val lsm2 = LsmStore(
            store = inner, shard = shard, schema = schema,
            cache = BlockCache(8L * 1024 * 1024), nodeId = "cn-1", scope = scope2,
            commitMode = CommitMode.LOCAL, localWalDir = root,
        )
        lsm2.open()

        val raw: ByteArray? = lsm2.get(keyOf(1), ReadTs(1_000))
        val got: List<Datum>? = raw?.let { RowCodec.decode(it, schema) }
        assertEquals<List<Datum>?>(
            listOf(Datum.I64(1), Datum.Str("alice")), got,
            "本地 WAL 的已 ACK 写入必须在重启后可见",
        )

        lsm2.close()
        scope2.cancel()
    }

    /** 控制 put 何时返回；其余操作直接代理。 */
    private class GatedStore(val delegate: MemoryObjectStore) : ObjectStore {
        private val gate = CompletableDeferred<Unit>()
        fun release() = gate.complete(Unit)
        override val caps: ObjectStoreCapabilities get() = delegate.caps
        override suspend fun put(key: String, data: ByteArray, precondition: Precondition?): ETag {
            // 只卡 WAL：manifest 提交要放行，否则连 open() 都过不去（第一版写测试时踩过）
            if (key.contains("/wal/")) gate.await()
            return delegate.put(key, data, precondition)
        }
        override suspend fun get(key: String, range: ByteRange?): ByteArray = delegate.get(key, range)
        override suspend fun delete(key: String): Boolean = delegate.delete(key)
        override suspend fun list(prefix: String, pageToken: String?, limit: Int): ListPage =
            delegate.list(prefix, pageToken, limit)
        override suspend fun head(key: String): ObjectMeta = delegate.head(key)
        override suspend fun exists(key: String): Boolean = delegate.exists(key)
    }
}
