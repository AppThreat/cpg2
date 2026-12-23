package io.shiftleft.passes
import scala.annotation.nowarn
import io.shiftleft.SerializedCpg
import io.shiftleft.codepropertygraph.Cpg
import io.shiftleft.utils.ExecutionContextProvider

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{Executors, LinkedBlockingQueue, ThreadFactory, TimeUnit}
import scala.annotation.nowarn
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, ExecutionContextExecutorService, Future}
import scala.util.Try

/* ConcurrentWriterCpgPass is a possible replacement for ParallelCpgPass and NewStylePass.
 *
 * Instead of returning an Iterator, generateParts() returns an Array. This means that the entire collection
 * of parts must live on the heap at the same time; on the other hand, there are no possible issues with iterator invalidation,
 * e.g. when running over all METHOD nodes and deleting some of them.
 *
 * Changes are applied sequentially, in the same order as the output of `runOnParts`, as opposed to `ParallelCpgPass`,
 * where the ordering of change application is non-deterministic. For this reason, ConcurrentWriterCpgPass only accepts a single KeyPool.
 *
 * However, as opposed to NewStylePass, changes are not buffered and applied in one go; instead, they are applied as the respective
 * `runOnPart` finishes, concurrently with other `runOnPart` invocations.
 *
 * Compared to NewStylePass, this avoids excessive peak memory consumption. On the other hand, `runOnPart` sees the CPG
 * in an intermediate state: No promises are made about which previous changes are already applied; and changes are
 * applied concurrently, such that all reads from the graph are potential race conditions. Furthermore, this variant has
 * higher constant overhead per part than NewStylePass, i.e. is better suited to passes that create few large diffs.
 *
 *
 * Initialization and cleanup of external resources or large datastructures can be done in the `init()` and `finish()`
 * methods. This may be better than using the constructor or GC, because e.g. SCPG chains of passes construct
 * passes eagerly, and releases them only when the entire chain has run.
 * */
object ConcurrentWriterCpgPass:
    import PassConfig.{cores, intProp}

    /** Tuning knobs, overridable via system properties (see [[PassConfig]]); invalid values fall
      * back to the core-derived defaults.
      */
    private[passes] def writerQueueCapacity: Int =
        intProp("odb.concurrentwriterpass.writerQueueCapacity", Math.max(2, (0.75 * cores).toInt))
    private[passes] def producerQueueCapacity: Int =
        intProp("odb.concurrentwriterpass.producerQueueCapacity", Math.max(4, (1.5 * cores).toInt))
    private[passes] def writerBatchSize: Int =
        intProp("odb.concurrentwriterpass.writerBatchSize", 4)
end ConcurrentWriterCpgPass

abstract class ConcurrentWriterCpgPass[T <: AnyRef](
  cpg: Cpg,
  @nowarn outName: String = "",
  keyPool: Option[KeyPool] = None
) extends NewStyleCpgPassBase[T]:

    @volatile private var nDiffT = -1

    protected lazy val cpuOptimizedExecutionContext: ExecutionContextExecutorService =
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        ExecutionContext.fromExecutorService(executor)

    override def finish(): Unit =
        try
            if cpuOptimizedExecutionContext ne null then cpuOptimizedExecutionContext.shutdownNow()
        catch
            case _: Exception =>
        finally
            super.finish()

    /** WARNING: runOnPart is executed in parallel to committing of graph modifications. The upshot
      * is that it is unsafe to read ANY data from cpg, on pain of bad race conditions
      *
      * Only use ConcurrentWriterCpgPass if you are _very_ sure that you avoid races.
      *
      * E.g. adding a CFG edge to node X races with reading an AST edge of node X.
      */
    @nowarn("id=E235") // Throwable on purpose: fatal errors must reach the caller
    override def createApplySerializeAndStore(
      serializedCpg: SerializedCpg,
      inverse: Boolean = false,
      prefix: String = ""
    ): Unit =
        val producerQueueCapacity = ConcurrentWriterCpgPass.producerQueueCapacity
        var nParts                = 0
        var nDiff                 = 0
        nDiffT = -1
        init()
        val parts = generateParts()
        nParts = parts.length
        val partIter        = parts.iterator
        val completionQueue = mutable.ArrayDeque[Future[Try[overflowdb.BatchedUpdate.DiffGraph]]]()
        val writer          = new Writer()
        val writerThread    = new Thread(writer)
        writerThread.setName("AppThreat cpg2 Writer")
        writerThread.start()
        implicit val ec: ExecutionContext = this.cpuOptimizedExecutionContext
        var failure: Throwable            = null
        try
            var done = false
            while !done && writer.raisedException.isEmpty do
                if completionQueue.size < producerQueueCapacity && partIter.hasNext then
                    val next = partIter.next()
                    completionQueue.append(FatalSafeTasks.submit {
                        val builder = new DiffGraphBuilder
                        runOnPart(builder, next.asInstanceOf[T])
                        builder.build()
                    })
                else if completionQueue.nonEmpty then
                    val res = FatalSafeTasks.await(completionQueue.removeHead())
                    nDiff += res.size
                    // A writer that raised an error ends the loop and is reported below; one that
                    // stopped without an error would otherwise drop this diff silently.
                    if !enqueue(writer, writerThread, Some(res)) && writer.raisedException.isEmpty
                    then
                        throw new IllegalStateException(
                          "The ConcurrentWriterCpgPass writer stopped before it applied every diff"
                        )
                else
                    done = true
                end if
            end while
        catch
            case t: Throwable =>
                failure = t
                throw t
        finally
            try
                if writer.raisedException.isEmpty then enqueue(writer, writerThread, None)
                writerThread.join()
                // A part's own failure wins; the writer's error, if any, is attached to it.
                (Option(failure), writer.raisedException) match
                    case (Some(primary), Some(writerError)) if primary ne writerError =>
                        primary.addSuppressed(writerError)
                    case (None, Some(writerError)) =>
                        throw new RuntimeException(
                          "Failure in ConcurrentWriterCpgPass",
                          writerError
                        )
                    case (None, None) if !writer.completed =>
                        throw new IllegalStateException(
                          "The ConcurrentWriterCpgPass writer stopped before it applied every diff"
                        )
                    case _ =>
            finally finish()
        end try
    end createApplySerializeAndStore

    /** Hands `item` to the writer, waiting while its queue is full. Returns false when the writer
      * stopped first, so the item was not taken.
      */
    private def enqueue(
      writer: Writer,
      writerThread: Thread,
      item: Option[overflowdb.BatchedUpdate.DiffGraph]
    ): Boolean =
        var offered = false
        while !offered && writerThread.isAlive && writer.raisedException.isEmpty do
            offered = writer.queue.offer(item, 50, TimeUnit.MILLISECONDS)
        offered

    private class Writer extends Runnable:
        private val batchSize = ConcurrentWriterCpgPass.writerBatchSize
        val queue = new LinkedBlockingQueue[Option[overflowdb.BatchedUpdate.DiffGraph]](
          ConcurrentWriterCpgPass.writerQueueCapacity
        )

        @volatile var raisedException: Option[Throwable] = None
        @volatile var completed                          = false

        @nowarn("id=E235") // Throwable on purpose: fatal errors must reach the caller
        override def run(): Unit =
            try
                nDiffT = 0
                val batchBuffer = new java.util.ArrayList[overflowdb.BatchedUpdate.DiffGraph](
                  batchSize
                )
                while true do
                    queue.take() match
                        case None =>
                            flushBatch(batchBuffer)
                            completed = true
                            return
                        case Some(diffGraph) =>
                            batchBuffer.add(diffGraph)
                            if batchBuffer.size() >= batchSize then
                                flushBatch(batchBuffer)
            catch
                case exception: InterruptedException => Thread.currentThread().interrupt()
                case t: Throwable =>
                    raisedException = Some(t)
                    queue.clear()
                    throw t

        private def flushBatch(batch: java.util.ArrayList[overflowdb.BatchedUpdate.DiffGraph])
          : Unit =
            if batch.size() > 0 then
                batch.forEach { diffGraph =>
                    val applied = overflowdb.BatchedUpdate
                        .applyDiff(cpg.graph, diffGraph, keyPool.orNull, null)
                        .transitiveModifications()
                    nDiffT += applied
                }
                batch.clear()
    end Writer
end ConcurrentWriterCpgPass
