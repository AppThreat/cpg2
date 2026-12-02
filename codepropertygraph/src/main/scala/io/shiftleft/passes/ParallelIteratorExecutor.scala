package io.shiftleft.passes

import scala.concurrent.ExecutionContext

class ParallelIteratorExecutor[T](iterator: Iterator[T])(implicit
  executionContext: ExecutionContext
):
    def map[D](func: T => D): Iterator[D] =
        val batchSize = 1000
        iterator.grouped(batchSize).flatMap { batch =>
            val futures = batch.map(element => FatalSafeTasks.submit(func(element))).toList
            futures.map(FatalSafeTasks.await)
        }
