package io.shiftleft.passes

import java.util.concurrent.ExecutionException
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Promise}

class ParallelIteratorExecutor[T](iterator: Iterator[T])(implicit
  executionContext: ExecutionContext
):
    def map[D](func: T => D): Iterator[D] =
        val batchSize = 1000
        iterator.grouped(batchSize).flatMap { batch =>
            val futures = batch.map { element =>
                val promise = Promise[D]()
                try
                    executionContext.execute(() =>
                        try promise.trySuccess(func(element))
                        catch case t: Throwable => promise.tryFailure(t)
                    )
                catch case t: Throwable => promise.tryFailure(t)
                promise.future
            }.toList
            futures.map { f =>
                try Await.result(f, Duration.Inf)
                catch
                    case e: ExecutionException
                        if e.getMessage == "Boxed Exception" && e.getCause != null =>
                        throw e.getCause
            }
        }
    end map
end ParallelIteratorExecutor
